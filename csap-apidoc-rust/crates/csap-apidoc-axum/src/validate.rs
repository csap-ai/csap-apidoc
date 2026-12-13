//! 请求参数校验中间件,模式(关闭 / 观察 / 拦截)见 [`Validator`]。

use std::collections::VecDeque;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};

use axum::body::{Body, Bytes, HttpBody};
use axum::extract::{FromRequestParts, MatchedPath, RawPathParams, Request};
use axum::http::{header, StatusCode};
use axum::response::Response;
use csap_apidoc::{param_type, Endpoint, RequestData, Validator};
use http_body::Frame;
use http_body_util::BodyExt;
use tower_layer::Layer;
use tower_service::Service;

use crate::filter::Rejected;

#[derive(Clone)]
pub struct ValidateLayer(Arc<Validator>);

impl ValidateLayer {
    pub fn new(validator: Validator) -> Self {
        ValidateLayer(Arc::new(validator))
    }
}

impl<S> Layer<S> for ValidateLayer {
    type Service = Validate<S>;

    fn layer(&self, inner: S) -> Self::Service {
        Validate {
            inner,
            validator: self.0.clone(),
        }
    }
}

#[derive(Clone)]
pub struct Validate<S> {
    inner: S,
    validator: Arc<Validator>,
}

impl<S> Service<Request> for Validate<S>
where
    S: Service<Request, Response = Response> + Clone + Send + 'static,
    S::Future: Send + 'static,
    S::Error: Send + 'static,
{
    type Response = Response;
    type Error = S::Error;
    type Future = Pin<Box<dyn Future<Output = Result<Response, S::Error>> + Send>>;

    fn poll_ready(&mut self, cx: &mut Context<'_>) -> Poll<Result<(), Self::Error>> {
        self.inner.poll_ready(cx)
    }

    fn call(&mut self, request: Request) -> Self::Future {
        let endpoint = request.extensions().get::<MatchedPath>().and_then(|p| {
            self.validator
                .endpoint(request.method().as_str(), p.as_str())
        });
        // poll_ready 过的是 self.inner,把它换出来用
        let clone = self.inner.clone();
        let mut inner = std::mem::replace(&mut self.inner, clone);
        let validator = self.validator.clone();
        Box::pin(async move {
            let request = match endpoint {
                Some(ep) => match check(&validator, &ep, request).await {
                    Ok(request) => request,
                    Err(response) => return Ok(response),
                },
                None => request,
            };
            inner.call(request).await
        })
    }
}

/// 读过的部分放回去,后面接上没读的部分。
struct Replay {
    head: VecDeque<Frame<Bytes>>,
    error: Option<axum::Error>,
    tail: Body,
}

impl HttpBody for Replay {
    type Data = Bytes;
    type Error = axum::Error;

    fn poll_frame(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<Frame<Bytes>, axum::Error>>> {
        if let Some(frame) = self.head.pop_front() {
            return Poll::Ready(Some(Ok(frame)));
        }
        if let Some(e) = self.error.take() {
            return Poll::Ready(Some(Err(e)));
        }
        Pin::new(&mut self.tail).poll_frame(cx)
    }
}

/// 读请求体(最多 `limit` 字节)。返回内容(超过上限或读取出错时为 `None`)和放回去的请求体。
async fn buffer(mut body: Body, limit: usize) -> (Option<Vec<u8>>, Body) {
    let mut head = VecDeque::new();
    let mut data = Vec::new();
    let mut error = None;
    let mut complete = true;
    while let Some(frame) = body.frame().await {
        match frame {
            Ok(frame) => {
                if let Some(chunk) = frame.data_ref() {
                    data.extend_from_slice(chunk);
                }
                head.push_back(frame);
                if data.len() > limit {
                    complete = false;
                    break;
                }
            }
            Err(e) => {
                error = Some(e);
                complete = false;
                break;
            }
        }
    }
    let replay = Replay {
        head,
        error,
        tail: body,
    };
    (complete.then_some(data), Body::new(replay))
}

async fn check(
    validator: &Validator,
    ep: &Endpoint,
    request: Request,
) -> Result<Request, Response> {
    let (mut parts, mut body) = request.into_parts();
    let path_params: Vec<(String, String)> =
        match RawPathParams::from_request_parts(&mut parts, &()).await {
            Ok(params) => params
                .iter()
                .map(|(k, v)| (k.to_string(), v.to_string()))
                .collect(),
            Err(_) => Vec::new(),
        };
    let needs_body = ep.checks.iter().any(|c| {
        matches!(
            c.location.as_str(),
            param_type::BODY | param_type::FORM | param_type::FORM_DATA
        )
    });
    let multipart = parts
        .headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.to_ascii_lowercase().starts_with("multipart/"));
    let mut data = None;
    if needs_body && !multipart {
        (data, body) = buffer(body, validator.body_limit()).await;
    }
    let result = validator.validate(
        ep,
        &RequestData {
            query: parts.uri.query().unwrap_or_default(),
            headers: &parts.headers,
            path_params: &path_params,
            body: data.as_deref(),
        },
    );
    match result {
        Ok(()) => Ok(Request::from_parts(parts, body)),
        Err(rejection) => {
            let mut response = Response::new(Body::from(rejection.body));
            *response.status_mut() =
                StatusCode::from_u16(rejection.status).unwrap_or(StatusCode::BAD_REQUEST);
            if let Ok(ct) = rejection.content_type.parse() {
                response.headers_mut().insert(header::CONTENT_TYPE, ct);
            }
            response.extensions_mut().insert(Rejected);
            Err(response)
        }
    }
}
