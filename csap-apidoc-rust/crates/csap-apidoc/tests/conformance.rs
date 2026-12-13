//! 请求校验黄金用例(Java、Go、Rust 共用),见 `docs/design/1.4.0-validation-alignment.md`。

use csap_apidoc::{Doc, FieldCheck, RequestData, ValidateRule, Validator};
use http::header::{HeaderName, HeaderValue, CONTENT_TYPE};
use http::HeaderMap;
use serde_json::Value;

const CASES: &str = concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/../../../docs/conformance/validation-cases.json"
);

fn text(v: &Value) -> String {
    v.as_str().unwrap_or_default().to_string()
}

#[test]
fn validation_golden_cases() {
    let file: Value = serde_json::from_str(&std::fs::read_to_string(CASES).expect(CASES)).unwrap();
    let cases = file["cases"].as_array().unwrap();
    assert!(
        cases.len() >= 71,
        "黄金用例应不少于 71 条,实际 {}",
        cases.len()
    );

    let validator = Validator::new(Doc::builder().build());
    let mut failures = Vec::new();
    for case in cases {
        let (field, request, expect) = (&case["field"], &case["request"], &case["expect"]);
        let location = text(&field["in"]);
        let mut check = FieldCheck {
            location: location.clone(),
            name: text(&field["name"]),
            field: text(&field["name"]),
            field_name: text(&field["name"]),
            required: field["required"].as_bool().unwrap_or_default(),
            rules: serde_json::from_value::<Vec<ValidateRule>>(field["rules"].clone())
                .unwrap_or_default(),
            ..FieldCheck::default()
        };
        let mut headers = HeaderMap::new();
        let mut body = None;
        if location == "BODY" {
            check.path = text(&field["path"])
                .split('.')
                .map(str::to_string)
                .collect();
            check.field = text(&field["path"]);
            check.field_name = check.path.last().cloned().unwrap_or_default();
            headers.insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
            body = request.get("body").map(Value::to_string);
        }
        if let Some(map) = request["headers"].as_object() {
            for (name, value) in map {
                headers.insert(
                    HeaderName::from_bytes(name.as_bytes()).unwrap(),
                    HeaderValue::from_bytes(text(value).as_bytes()).unwrap(),
                );
            }
        }
        let path_params: Vec<(String, String)> = request["pathParams"]
            .as_object()
            .into_iter()
            .flatten()
            .map(|(k, v)| (k.clone(), text(v)))
            .collect();
        let query = text(&request["query"]);
        let violation = validator.check(
            "conformance",
            &[check],
            &RequestData {
                query: &query,
                headers: &headers,
                path_params: &path_params,
                body: body.as_deref().map(str::as_bytes),
            },
        );
        let expected_ok = expect["ok"].as_bool().unwrap();
        let matches = match &violation {
            None => expected_ok,
            Some(v) => {
                !expected_ok && v.rule == text(&expect["rule"]) && v.code == text(&expect["code"])
            }
        };
        if !matches {
            failures.push(format!(
                "{}: 期望 {expect},实际 {:?}",
                text(&case["id"]),
                violation.map(|v| (v.rule, v.code))
            ));
        }
    }
    assert!(failures.is_empty(), "{}", failures.join("\n"));
}
