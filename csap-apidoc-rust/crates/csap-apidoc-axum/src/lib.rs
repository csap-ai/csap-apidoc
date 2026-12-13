//! csap-apidoc 的 axum 适配(**预览**):文档接口、返回字段过滤、请求校验。
//!
//! ```ignore
//! let app = ApiRouter::new(doc.clone())
//!     .get("/api/v1/users/{id}", Op::new("example.UserController", "get").resp::<User>(), get_user)
//!     .into_router()
//!     .layer(ValidateLayer::new(Validator::new(doc.clone()).mode(Mode::Enforce)))
//!     .layer(FilterLayer::new(doc));
//! ```
//!
//! 两个中间件要用 `Router::layer` / `route_layer` 装(需要路由匹配后的 `MatchedPath`),
//! 并且装在路由注册之后。

mod filter;
mod validate;

use std::time::Duration;

use axum::extract::{Path, RawQuery};
use axum::handler::Handler;
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, on, MethodFilter};
use axum::Router;
use csap_apidoc::{Doc, Op, Reply};

pub use filter::{success_field, Filter, FilterLayer, RequestInfo};
pub use validate::{Validate, ValidateLayer};

/// 同时注册路由和接口文档。axum 列不出已注册的路由,只有经它(或 [`Doc::register`])声明的接口才进文档。
pub struct ApiRouter<S = ()> {
    doc: Doc,
    router: Router<S>,
}

macro_rules! verbs {
    ($($name:ident => $filter:ident, $method:literal;)+) => {$(
        pub fn $name<H, T>(self, path: &str, op: Op, handler: H) -> Self
        where
            H: Handler<T, S>,
            T: 'static,
        {
            self.add(MethodFilter::$filter, $method, path, op, handler)
        }
    )+};
}

impl<S> ApiRouter<S>
where
    S: Clone + Send + Sync + 'static,
{
    pub fn new(doc: Doc) -> Self {
        ApiRouter {
            doc,
            router: Router::new(),
        }
    }

    verbs! {
        get => GET, "GET";
        post => POST, "POST";
        put => PUT, "PUT";
        delete => DELETE, "DELETE";
        patch => PATCH, "PATCH";
    }

    fn add<H, T>(
        mut self,
        filter: MethodFilter,
        method: &str,
        path: &str,
        op: Op,
        handler: H,
    ) -> Self
    where
        H: Handler<T, S>,
        T: 'static,
    {
        self.doc.register(method, path, op);
        self.router = self.router.route(path, on(filter, handler));
        self
    }

    /// 业务路由加上 `/csap/apidoc*` 文档接口。
    pub fn into_router(self) -> Router<S> {
        self.router.merge(doc_routes(&self.doc))
    }
}

fn response(reply: Reply) -> Response {
    let status = StatusCode::from_u16(reply.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
    match reply.content_type {
        Some(ct) => (status, [(header::CONTENT_TYPE, ct)], reply.body).into_response(),
        None => status.into_response(),
    }
}

fn guarded(doc: &Doc, headers: &HeaderMap, f: impl FnOnce(&Doc) -> Reply) -> Response {
    if !doc.authorized(headers) {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    response(f(doc))
}

/// `/csap/apidoc`、`/parent`、`/method`、`/{分组}`,返回内容与 Java、Go 版一致。
pub fn doc_routes<S>(doc: &Doc) -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    let (all, parent, method, by_name) = (doc.clone(), doc.clone(), doc.clone(), doc.clone());
    Router::new()
        .route(
            "/csap/apidoc",
            get(move |RawQuery(q): RawQuery, headers: HeaderMap| async move {
                guarded(&all, &headers, |d| {
                    d.serve_doc(q.as_deref().unwrap_or_default())
                })
            }),
        )
        .route(
            "/csap/apidoc/parent",
            get(move |headers: HeaderMap| async move {
                guarded(&parent, &headers, Doc::serve_parent)
            }),
        )
        .route(
            "/csap/apidoc/method",
            get(move |RawQuery(q): RawQuery, headers: HeaderMap| async move {
                guarded(&method, &headers, |d| {
                    d.serve_method(q.as_deref().unwrap_or_default())
                })
            }),
        )
        .route(
            "/csap/apidoc/{*name}",
            get(
                move |Path(name): Path<String>, RawQuery(q): RawQuery, headers: HeaderMap| async move {
                    guarded(&by_name, &headers, |d| {
                        d.serve_by_name(&name, q.as_deref().unwrap_or_default())
                    })
                },
            ),
        )
}

/// 定期检查规则文件,变化后重新加载(文档、过滤、校验一起更新,不用重启)。
pub fn watch(doc: Doc, interval: Duration) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut tick = tokio::time::interval(interval);
        loop {
            tick.tick().await;
            doc.reload_if_changed();
        }
    })
}
