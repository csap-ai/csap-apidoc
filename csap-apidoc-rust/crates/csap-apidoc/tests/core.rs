//! 规则读取、文档生成、过滤掩码。

// 这些类型只用来描述结构
#![allow(dead_code)]

use std::collections::HashSet;

use csap_apidoc::{
    compile_mask, prune, ApiType, Doc, MemoryRules, Op, PruneError, RuleSource, YamlDir,
};
use serde_json::Value;

#[derive(ApiType)]
struct Query {
    limit: Option<i32>,
    #[api(doc = "令牌")]
    token: String,
}

#[derive(serde::Serialize, ApiType)]
#[serde(rename_all = "camelCase")]
struct Item {
    item_id: i64,
    secret_key: String,
    #[serde(skip)]
    #[allow(dead_code)]
    internal: std::time::Instant,
    #[serde(flatten)]
    audit: Audit,
    #[serde(rename = "kids")]
    children: Vec<Item>,
}

#[derive(serde::Serialize, ApiType)]
struct Audit {
    /// 创建人
    created_by: String,
}

fn method(doc: &Doc, path: &str) -> Value {
    let all: Value = serde_json::from_str(&doc.serve_doc("").body).unwrap();
    all["data"]["apiList"][0]["methodList"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["apiPath"][0] == path)
        .unwrap()
        .clone()
}

/// 与 Go、Java 1.5.1 一致:`<名>.<名>` 优先,没有时回退纯 `<名>`;只对请求规则回退。
#[test]
fn single_value_param_plain_key_fallback() {
    let rules = MemoryRules::from_yaml(
        r#"
g.Controller:
  list:
    request:
      limit: {description: 纯名规则, required: true}
      token: {description: 不该生效}
      token.token: {description: 全名规则}
"#,
    )
    .unwrap();
    let doc = Doc::builder().rules(rules).build();
    doc.register(
        "GET",
        "/items",
        Op::new("g.Controller", "list").query::<Query>(),
    );
    let m = method(&doc, "/items");
    let limit = &m["request"][0]["parameters"][0];
    assert_eq!(limit["description"], "纯名规则");
    assert_eq!(limit["required"], true);
    assert_eq!(limit["keyName"], "limit.limit");
    assert_eq!(m["request"][1]["parameters"][0]["description"], "全名规则");
    let checks = &doc.snapshot().endpoint("GET", "/items").unwrap().checks;
    assert!(checks.iter().any(|c| c.name == "limit" && c.required));
}

#[test]
fn serde_names_flatten_recursion_and_response_rules() {
    let rules = MemoryRules::from_yaml(
        r#"
g.Controller:
  get:
    response:
      item_id: {include: true}
      createdBy:
      created_by: {include: true}
      kids: {include: true}
      kids.itemId: {include: true, description: 子项}
"#,
    )
    .unwrap();
    let doc = Doc::builder().rules(rules).build();
    doc.register(
        "GET",
        "/items/{id}",
        Op::new("g.Controller", "get").resp::<Item>(),
    );
    let m = method(&doc, "/items/{id}");
    let names: Vec<&str> = m["response"][0]["parameters"]
        .as_array()
        .unwrap()
        .iter()
        .map(|p| p["name"].as_str().unwrap())
        .collect();
    // 规则写下划线、字段是驼峰也能匹配;递归类型不展开自身
    assert_eq!(names, ["itemId", "created_by", "kids"]);
    assert_eq!(m["response"][0]["parameters"][2]["dataType"], "List<Item>");
    let mask = doc
        .snapshot()
        .endpoint("GET", "/items/{id}")
        .unwrap()
        .response_mask
        .clone()
        .unwrap();
    let src = br#"{"item_id":1,"secretKey":"s","created_by":"u","kids":[{"itemId":2}]}"#;
    let out = prune(src, &mask).unwrap();
    assert_eq!(
        String::from_utf8(out).unwrap(),
        r#"{"item_id":1,"created_by":"u","kids":[{"itemId":2}]}"#
    );
}

#[test]
fn rules_that_match_nothing_do_not_filter() {
    let rules = MemoryRules::from_yaml(
        "g.Controller:\n  get:\n    response:\n      gone.field: {include: true}\n",
    )
    .unwrap();
    let doc = Doc::builder().rules(rules).build();
    doc.register("GET", "/x", Op::new("g.Controller", "get").resp::<Item>());
    assert!(doc
        .snapshot()
        .endpoint("GET", "/x")
        .unwrap()
        .response_mask
        .is_none());
}

#[test]
fn prune_keeps_format_and_handles_maps() {
    let paths: Vec<String> = ["data", "data.byName", "data.byName.id"]
        .map(String::from)
        .to_vec();
    let mask = compile_mask(&paths, &HashSet::from(["data.byName".to_string()]));
    let src = "{\n  \"x\": 1,\n  \"data\": {\"by_name\": {\"a\": {\"id\": 1, \"p\": \"}\"}}}\n}\n";
    let out = prune(src.as_bytes(), &mask).unwrap();
    assert_eq!(
        String::from_utf8(out).unwrap(),
        "{\n  \"data\": {\"by_name\": {\"a\": {\"id\": 1}}}\n}\n"
    );
    assert_eq!(prune(b"{\"data\":", &mask), Err(PruneError::Syntax));
    let deep = format!("{{\"data\":{{\"byName\":{{\"k\":{}", "[".repeat(100_000));
    assert_eq!(prune(deep.as_bytes(), &mask), Err(PruneError::TooDeep));
}

#[test]
fn yaml_dir_merges_files_and_reports_broken_ones() {
    let dir = std::env::temp_dir().join(format!("csap-apidoc-yaml-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(
        dir.join("a-method-field.yaml"),
        "g.A:\n  get:\n    request:\n      id: {validate: [{type: Pattern, pattern: PATTERN_1, code: 1001, level: 1}]}\n  empty:\n\"@templates\": {}\ng.Empty:\n",
    )
    .unwrap();
    std::fs::write(dir.join("b-method-field.yaml"), "g.A:\n  other: {}\n").unwrap();
    std::fs::write(dir.join("c.yaml"), ": : :\n").unwrap();
    let source = YamlDir::new(&dir);
    let loaded = source.load();
    assert_eq!(loaded.errors.len(), 1, "{:?}", loaded.errors);
    // 同名分组以文件名靠前的为准
    assert_eq!(
        loaded.rules.keys().collect::<Vec<_>>(),
        ["g.A.empty", "g.A.get"]
    );
    let rule = loaded.rules["g.A.get"].request.as_ref().unwrap()["id"]
        .clone()
        .unwrap();
    assert_eq!(rule.validate.unwrap()[0].code, "1001");

    // 第一次加载用成功的部分;之后有文件坏了就保留上一次的规则
    let doc = Doc::builder().rules(YamlDir::new(&dir)).build();
    doc.register("GET", "/a", Op::new("g.A", "get").query::<Query>());
    assert!(doc.refresh().is_err());
    std::fs::remove_file(dir.join("c.yaml")).unwrap();
    assert!(doc.reload_if_changed());
    assert!(!doc.reload_if_changed());
    std::fs::remove_dir_all(&dir).unwrap();
}
