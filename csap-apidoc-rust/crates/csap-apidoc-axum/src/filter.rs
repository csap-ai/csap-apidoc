//! 返回字段过滤中间件:接口配置了返回规则时,按白名单裁剪 JSON 返回。

use std::collections::HashSet;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};

use axum::body::{Body, Bytes};
use axum::extract::{MatchedPath, Request};
use axum::http::{header, HeaderMap, Method, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use csap_apidoc::{prune, Doc, Node, PruneError};
use http_body_util::BodyExt;
use tower_layer::Layer;
use tower_service::Service;

/// 校验中间件拦截时的响应带这个标记,过滤中间件原样放行。
#[derive(Clone, Copy)]
pub(crate) struct Rejected;

/// [`FilterLayer::should_filter`] 能看到的请求信息。
pub struct RequestInfo {
    pub method: Method,
    pub uri: Uri,
    pub headers: HeaderMap,
}

type ShouldFilter = Box<dyn Fn(&RequestInfo, StatusCode) -> bool + Send + Sync>;
type ShouldFilterBody = Box<dyn Fn(StatusCode, &[u8]) -> bool + Send + Sync>;

struct Config {
    doc: Doc,
    disabled: HashSet<String>,
    should_filter: Option<ShouldFilter>,
    should_filter_body: Option<ShouldFilterBody>,
}

/// 默认只裁剪 2xx 响应,4xx/5xx 的错误体原样输出。没有返回规则的接口不缓冲、不受影响。
/// 压缩中间件要装在它外层。
#[derive(Clone)]
pub struct FilterLayer(Arc<Config>);

impl FilterLayer {
    pub fn new(doc: Doc) -> Self {
        FilterLayer(Arc::new(Config {
            doc,
            disabled: HashSet::new(),
            should_filter: None,
            should_filter_body: None,
        }))
    }

    fn config(&mut self) -> &mut Config {
        Arc::get_mut(&mut self.0).expect("configure FilterLayer before cloning it")
    }

    /// 关掉个别接口(`分组.接口`)的过滤。
    pub fn disable(mut self, key: impl Into<String>) -> Self {
        self.config().disabled.insert(key.into());
        self
    }

    /// 按请求和状态码决定是否裁剪,替换默认的"只裁剪 2xx"。
    pub fn should_filter(
        mut self,
        f: impl Fn(&RequestInfo, StatusCode) -> bool + Send + Sync + 'static,
    ) -> Self {
        self.config().should_filter = Some(Box::new(f));
        self
    }

    /// 按响应体细判,用于业务失败也返回 HTTP 200 的接口,返回 false 时原样输出。见 [`success_field`]。
    pub fn should_filter_body(
        mut self,
        f: impl Fn(StatusCode, &[u8]) -> bool + Send + Sync + 'static,
    ) -> Self {
        self.config().should_filter_body = Some(Box::new(f));
        self
    }
}

/// 响应体是 JSON 且 `path`(点号分隔)指向的字段不等于 `want`(JSON 写法,如 `true`、`0`、`"0"`)时不裁剪。
/// 判断不了(不是 JSON、没有这个字段)时照常裁剪。
pub fn success_field(
    path: &'static str,
    want: &'static str,
) -> impl Fn(StatusCode, &[u8]) -> bool + Send + Sync {
    move |_, body| {
        let Ok(mut current) = serde_json::from_slice::<serde_json::Value>(body) else {
            return true;
        };
        for seg in path.split('.') {
            match current.as_object_mut().and_then(|o| o.remove(seg)) {
                Some(v) => current = v,
                None => return true,
            }
        }
        match (&current, want.trim_matches('"')) {
            (serde_json::Value::String(s), want) => s == want,
            (serde_json::Value::Bool(b), want) => b.to_string() == want,
            (serde_json::Value::Number(n), want) => n.as_f64() == want.parse().ok(),
            _ => true,
        }
    }
}

impl<S> Layer<S> for FilterLayer {
    type Service = Filter<S>;

    fn layer(&self, inner: S) -> Self::Service {
        Filter {
            inner,
            config: self.0.clone(),
        }
    }
}

#[derive(Clone)]
pub struct Filter<S> {
    inner: S,
    config: Arc<Config>,
}

impl<S> Service<Request> for Filter<S>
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
        let config = self.config.clone();
        let mask = request.extensions().get::<MatchedPath>().and_then(|p| {
            let ep = config
                .doc
                .snapshot()
                .endpoint(request.method().as_str(), p.as_str())?;
            ep.response_mask
                .clone()
                .filter(|_| !config.disabled.contains(&ep.key))
        });
        let info = mask.as_ref().map(|_| RequestInfo {
            method: request.method().clone(),
            uri: request.uri().clone(),
            headers: request.headers().clone(),
        });
        let future = self.inner.call(request);
        Box::pin(async move {
            let response = future.await?;
            Ok(match (mask, info) {
                (Some(mask), Some(info)) => apply(&config, &mask, &info, response).await,
                _ => response,
            })
        })
    }
}

fn is_json(headers: &HeaderMap, body: &[u8]) -> bool {
    match headers.get(header::CONTENT_TYPE) {
        Some(ct) => {
            let ct = ct.to_str().unwrap_or_default();
            let ct = ct.split(';').next().unwrap_or_default().trim();
            ct.eq_ignore_ascii_case("application/json")
                || ct.to_ascii_lowercase().ends_with("+json")
        }
        // 没设 Content-Type 时按内容判断,避免漏过滤
        None => matches!(
            body.iter().find(|b| !b.is_ascii_whitespace()),
            Some(b'{' | b'[')
        ),
    }
}

async fn apply(config: &Config, mask: &Node, info: &RequestInfo, response: Response) -> Response {
    let status = response.status();
    let wanted = match &config.should_filter {
        Some(f) => f(info, status),
        None => status.is_success(),
    };
    if !wanted || response.extensions().get::<Rejected>().is_some() {
        return response;
    }
    let (mut parts, body) = response.into_parts();
    if info.method == Method::HEAD {
        // 长度是裁剪前的,去掉
        parts.headers.remove(header::CONTENT_LENGTH);
        return Response::from_parts(parts, body);
    }
    // 明确不是 JSON 的响应(SSE、文件下载等)不缓冲,原样放行
    if parts.headers.contains_key(header::CONTENT_TYPE) && !is_json(&parts.headers, b"") {
        return Response::from_parts(parts, body);
    }
    let bytes = match body.collect().await {
        Ok(c) => c.to_bytes(),
        Err(e) => {
            tracing::error!("apidoc: read response body: {e}");
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    };
    let body_wanted = config
        .should_filter_body
        .as_ref()
        .is_none_or(|f| f(status, &bytes));
    let out = if body_wanted && is_json(&parts.headers, &bytes) {
        match prune(&bytes, mask) {
            Ok(out) => Bytes::from(out),
            // 嵌套过深时不能放行:放行等于绕过过滤
            Err(PruneError::TooDeep) => {
                tracing::error!("apidoc: response nested too deeply to filter");
                return StatusCode::INTERNAL_SERVER_ERROR.into_response();
            }
            Err(e) => {
                tracing::warn!("apidoc: response not filtered: {e}");
                bytes
            }
        }
    } else {
        bytes
    };
    parts.headers.remove(header::CONTENT_LENGTH);
    Response::from_parts(parts, Body::from(out))
}
