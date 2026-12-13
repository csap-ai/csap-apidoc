//! 文档输出与 Go 版逐行一致:同一个示例应用、同一份规则,对比 `/csap/apidoc*` 的返回。
//! 基准在 `parity/golden/`,由 `parity/main.go` 生成(`cd tests/parity && go run .`)。

#[path = "../../../examples/axum-basic/src/app.rs"]
mod app;

use axum::body::Body;
use axum::http::{header, Request};
use serde_json::Value;
use tower::ServiceExt;

const RULES: &str = concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/../../examples/axum-basic/rules"
);

async fn call(method: &str, uri: &str, body: &str) -> String {
    let (_, router) = app::build(RULES);
    let request = Request::builder()
        .method(method)
        .uri(uri)
        .header(header::CONTENT_TYPE, "application/json")
        .body(Body::from(body.to_string()))
        .unwrap();
    let response = router.oneshot(request).await.unwrap();
    let bytes = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .unwrap();
    String::from_utf8(bytes.to_vec()).unwrap()
}

/// 去掉两种语言必然不同的行(类型全名、语言里的类型名)和时间戳。
fn comparable(text: &str) -> Vec<&str> {
    text.lines()
        .filter(|l| {
            let l = l.trim_start();
            !["\"name\":", "\"longDataType\":", "\"time\":"]
                .iter()
                .any(|k| l.starts_with(k))
        })
        .collect()
}

/// 模型节点之外的 `name`(字段名、分组名、接口名)必须相同。
fn strip_type_names(v: &mut Value) {
    match v {
        Value::Object(m) => {
            if m.contains_key("modelType")
                && m.contains_key("parameters")
                && !m.contains_key("keyName")
            {
                m.remove("name");
            }
            m.remove("longDataType");
            m.remove("time");
            m.values_mut().for_each(strip_type_names);
        }
        Value::Array(a) => a.iter_mut().for_each(strip_type_names),
        _ => {}
    }
}

#[tokio::test]
async fn same_output_as_go() {
    for (file, uri) in [
        ("doc.json", "/csap/apidoc"),
        ("parent.json", "/csap/apidoc/parent"),
        (
            "method.json",
            "/csap/apidoc/method?name=example.UserController&key=example.UserController.create",
        ),
    ] {
        let path = format!("{}/tests/parity/golden/{file}", env!("CARGO_MANIFEST_DIR"));
        let golden = std::fs::read_to_string(&path).expect(&path);
        let actual = call("GET", uri, "").await;
        let parse = |s: &str| {
            let mut v: Value = serde_json::from_str(s).unwrap();
            strip_type_names(&mut v);
            v
        };
        assert_eq!(parse(&actual), parse(&golden), "{file}");
        assert_eq!(comparable(&actual), comparable(&golden), "{file} 格式");
    }
}

#[tokio::test]
async fn example_filters_and_validates() {
    let body = call("GET", "/api/v1/users/7", "").await;
    assert!(body.contains(r#""data":{"id":7,"name":"张三"}"#), "{body}");
    let body = call("POST", "/api/v1/users", r#"{"name":"a"}"#).await;
    assert!(body.contains(r#""code":"1002""#), "{body}");
    let body = call("POST", "/api/v1/users", r#"{"name":"张三","phone":"1"}"#).await;
    assert!(body.contains(r#""code":"1003""#), "{body}");
}
