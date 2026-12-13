//! 过滤、校验、文档接口的端到端行为,场景移植自 Go 版 `internal/adaptertest`。

// 这些类型只用来描述结构
#![allow(dead_code)]

use std::sync::{Arc, Mutex};

use axum::body::{Body, Bytes};
use axum::extract::{Path, Query};
use axum::http::{header, Request, StatusCode};
use axum::response::IntoResponse;
use axum::Router;
use csap_apidoc::{ApiType, Doc, MemoryRules, Mode, Op, Validator, Wrapper};
use csap_apidoc_axum::{success_field, ApiRouter, FilterLayer, ValidateLayer};
use tower::ServiceExt;

#[derive(ApiType)]
struct ApiResult<T> {
    #[api(force)]
    code: String,
    #[api(force)]
    message: String,
    #[api(force)]
    data: Option<T>,
    success: bool,
}

#[derive(ApiType)]
struct User {
    id: i64,
    name: String,
    password: String,
}

#[derive(ApiType)]
struct CreateUser {
    name: String,
}

const RULES: &str = r#"
U:
  get:
    response:
      data.id: {include: true}
      data.name: {include: true}
  noct:
    response:
      a: {include: true}
  create:
    request:
      request.name:
        required: true
        validate: [{type: NotEmpty, code: "1001", message: 名称不能为空}]
"#;

const FULL: &str =
    r#"{"code":"0","message":"m","data":{"id":1,"name":"a","password":"p"},"success":true}"#;

fn json(status: StatusCode, body: String) -> impl IntoResponse {
    (status, [(header::CONTENT_TYPE, "application/json")], body)
}

#[derive(serde::Deserialize)]
struct Fail {
    fail: Option<u8>,
    biz: Option<u8>,
}

async fn get_user(Path(id): Path<String>, Query(q): Query<Fail>) -> impl IntoResponse {
    let status = if q.fail.is_some() {
        StatusCode::INTERNAL_SERVER_ERROR
    } else {
        StatusCode::CREATED
    };
    let body = FULL
        .replace(r#""name":"a""#, &format!(r#""name":"{id}""#))
        .replace("true", if q.biz.is_some() { "false" } else { "true" });
    json(status, body)
}

/// 回显请求体,确认校验读过之后业务还能读到。
async fn echo(body: Bytes) -> impl IntoResponse {
    json(StatusCode::OK, String::from_utf8_lossy(&body).into_owned())
}

struct App {
    doc: Doc,
    rules: MemoryRules,
    router: Router,
}

fn app_with(mode: Mode, filter: impl FnOnce(FilterLayer) -> FilterLayer) -> App {
    let rules = MemoryRules::from_yaml(RULES).unwrap();
    let doc = Doc::builder()
        .rules(rules.clone())
        .wrapper(Wrapper::new::<ApiResult<()>>())
        .doc_auth(|h| !h.contains_key("x-deny"))
        .build();
    let router = ApiRouter::new(doc.clone())
        .get(
            "/api/users/{id}",
            Op::new("U", "get")
                .path_param::<i64>("id", "ID")
                .resp::<User>(),
            get_user,
        )
        .post(
            "/api/users",
            Op::new("U", "create").body::<CreateUser>(),
            echo,
        )
        .get(
            "/api/noct",
            Op::new("U", "noct").no_wrap().resp::<serde_json::Value>(),
            || async { Body::from(r#"{"a":1,"b":2}"#) },
        )
        .into_router()
        .layer(ValidateLayer::new(
            Validator::new(doc.clone()).mode(mode).max_body_bytes(64),
        ))
        .layer(filter(FilterLayer::new(doc.clone())));
    App { doc, rules, router }
}

fn app(mode: Mode) -> App {
    app_with(mode, |f| f)
}

async fn send(app: &App, method: &str, uri: &str, body: &str) -> (StatusCode, String) {
    let mut request = Request::builder().method(method).uri(uri);
    if !body.is_empty() {
        request = request.header(header::CONTENT_TYPE, "application/json");
    }
    let response = app
        .router
        .clone()
        .oneshot(request.body(Body::from(body.to_string())).unwrap())
        .await
        .unwrap();
    let status = response.status();
    let bytes = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .unwrap();
    (status, String::from_utf8(bytes.to_vec()).unwrap())
}

#[tokio::test]
async fn filters_response_and_reloads_rules() {
    let app = app(Mode::Off);
    let (status, body) = send(&app, "GET", "/api/users/7", "").await;
    assert_eq!(status, StatusCode::CREATED);
    assert_eq!(
        body,
        r#"{"code":"0","message":"m","data":{"id":1,"name":"7"}}"#
    );
    // 没设 Content-Type 的 JSON 也要过滤
    assert_eq!(send(&app, "GET", "/api/noct", "").await.1, r#"{"a":1}"#);
    // HEAD 走 GET 的 handler
    assert_eq!(
        send(&app, "HEAD", "/api/users/7", "").await.0,
        StatusCode::CREATED
    );

    let mut rules = csap_apidoc::MethodRules::default();
    let rule = csap_apidoc::FieldRule {
        include: Some(true),
        ..Default::default()
    };
    rules.response = Some([("data.id".to_string(), Some(rule))].into());
    app.rules.set("U.get", rules);
    assert!(app.doc.reload_if_changed());
    assert_eq!(
        send(&app, "GET", "/api/users/7", "").await.1,
        r#"{"code":"0","message":"m","data":{"id":1}}"#
    );
}

#[tokio::test]
async fn error_status_disabled_endpoint_and_hooks() {
    let full = |id: &str| FULL.replace(r#""name":"a""#, &format!(r#""name":"{id}""#));
    let app = app(Mode::Off);
    let (status, body) = send(&app, "GET", "/api/users/1?fail=1", "").await;
    assert_eq!(
        (status, body),
        (StatusCode::INTERNAL_SERVER_ERROR, full("1"))
    );

    let off = app_with(Mode::Off, |f| f.disable("U.get"));
    assert_eq!(send(&off, "GET", "/api/users/1", "").await.1, full("1"));

    let custom = app_with(Mode::Off, |f| {
        f.should_filter(|r, _| r.uri.query() != Some("raw"))
    });
    assert_eq!(
        send(&custom, "GET", "/api/users/1?raw", "").await.1,
        full("1")
    );
    assert!(!send(&custom, "GET", "/api/users/1?fail=1", "")
        .await
        .1
        .contains("password"));

    let biz = app_with(Mode::Off, |f| {
        f.should_filter_body(success_field("success", "true"))
    });
    assert!(!send(&biz, "GET", "/api/users/1", "")
        .await
        .1
        .contains("password"));
    assert!(send(&biz, "GET", "/api/users/1?biz=1", "")
        .await
        .1
        .contains("password"));
}

#[tokio::test]
async fn validates_requests() {
    let app = app(Mode::Enforce);
    let (status, body) = send(&app, "POST", "/api/users", r#"{"name":""}"#).await;
    assert_eq!(status, StatusCode::OK);
    assert!(body.contains(r#""code":"1001""#), "{body}");
    assert!(body.contains("字段name,名称不能为空"), "{body}");
    assert_eq!(
        send(&app, "POST", "/api/users", r#"{"name":"ok","x":1}"#)
            .await
            .1,
        r#"{"name":"ok","x":1}"#
    );
    // 路径参数类型;拦截响应不会被返回过滤裁掉
    let (_, body) = send(&app, "GET", "/api/users/abc", "").await;
    assert!(
        body.contains("数据格式错误") && body.contains(r#""success":false"#),
        "{body}"
    );
    // 超过上限:跳过请求体校验,业务仍能读到完整内容
    let big = format!(r#"{{"name":"","pad":"{}"}}"#, "x".repeat(200));
    assert_eq!(send(&app, "POST", "/api/users", &big).await.1, big);
}

#[tokio::test]
async fn observe_records_and_passes() {
    let seen = Arc::new(Mutex::new(Vec::new()));
    let record = seen.clone();
    let rules = MemoryRules::from_yaml(RULES).unwrap();
    let doc = Doc::builder().rules(rules).build();
    let router = ApiRouter::new(doc.clone())
        .post(
            "/api/users",
            Op::new("U", "create").body::<CreateUser>(),
            echo,
        )
        .into_router()
        .layer(ValidateLayer::new(
            Validator::new(doc.clone())
                .mode(Mode::Observe)
                .on_violation(move |v| record.lock().unwrap().push(v.field.clone())),
        ));
    let app = App {
        doc,
        rules: MemoryRules::default(),
        router,
    };
    assert_eq!(
        send(&app, "POST", "/api/users", r#"{"name":""}"#).await.1,
        r#"{"name":""}"#
    );
    assert_eq!(*seen.lock().unwrap(), ["request.name"]);
}

#[tokio::test]
async fn nested_router_matches_full_path() {
    let doc = Doc::builder()
        .rules(MemoryRules::from_yaml(RULES).unwrap())
        .build();
    doc.register(
        "GET",
        "/v1/noct",
        Op::new("U", "noct").resp::<std::collections::HashMap<String, i32>>(),
    );
    let inner = Router::new().route(
        "/noct",
        axum::routing::get(|| async { axum::Json(serde_json::json!({"a":1,"b":2})) }),
    );
    let router = Router::new()
        .nest("/v1", inner)
        .layer(FilterLayer::new(doc.clone()));
    let app = App {
        doc,
        rules: MemoryRules::default(),
        router,
    };
    assert_eq!(send(&app, "GET", "/v1/noct", "").await.1, r#"{"a":1}"#);
}

#[tokio::test]
async fn doc_endpoints() {
    let app = app(Mode::Off);
    for path in [
        "/csap/apidoc",
        "/csap/apidoc?flush=true",
        "/csap/apidoc/parent",
        "/csap/apidoc/U?key=U.get",
        "/csap/apidoc/method?name=U&key=U.get",
    ] {
        let (status, body) = send(&app, "GET", path, "").await;
        assert_eq!(status, StatusCode::OK, "{path}");
        assert!(body.contains("/api/users/{id}"), "{path}: {body}");
    }
    assert_eq!(
        send(&app, "GET", "/csap/apidoc/method", "").await.0,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        send(&app, "GET", "/csap/apidoc/method?name=U&key=no", "").await,
        (StatusCode::OK, String::new())
    );
    let denied = app
        .router
        .clone()
        .oneshot(
            Request::builder()
                .uri("/csap/apidoc")
                .header("x-deny", "1")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(denied.status(), StatusCode::UNAUTHORIZED);
}

/// 有返回规则的接口返回非 JSON 时原样放行(不缓冲,流式响应不会卡住)。
#[tokio::test]
async fn non_json_passes_without_buffering() {
    let doc = Doc::builder()
        .rules(MemoryRules::from_yaml(RULES).unwrap())
        .build();
    let router = ApiRouter::new(doc.clone())
        .get(
            "/sse",
            Op::new("U", "noct").resp::<std::collections::HashMap<String, i32>>(),
            || async {
                (
                    [(header::CONTENT_TYPE, "text/event-stream")],
                    Body::from("data: 1\n\n"),
                )
            },
        )
        .into_router()
        .layer(FilterLayer::new(doc.clone()));
    let response = router
        .oneshot(Request::builder().uri("/sse").body(Body::empty()).unwrap())
        .await
        .unwrap();
    let bytes = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .unwrap();
    assert_eq!(&bytes[..], b"data: 1\n\n");
}
