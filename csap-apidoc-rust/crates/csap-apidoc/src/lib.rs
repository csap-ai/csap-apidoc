//! CSAP Apidoc 的 Rust 实现(**预览**)。
//!
//! 运行时根据接口声明([`Op`])、结构体信息(`#[derive(ApiType)]`)和字段规则(YAML)生成接口文档,
//! 并据此过滤返回字段、校验请求参数。协议与规则文件格式和 Java、Go 版一致。
//!
//! 本 crate 与 Web 框架无关,axum 适配见 `csap-apidoc-axum`。

// 让派生宏生成的 `::csap_apidoc::...` 路径在本 crate 的测试里也能用
extern crate self as csap_apidoc;

mod builder;
mod doc;
mod filter;
mod json;
mod model;
mod op;
mod patterns;
mod protocol;
mod rules;
mod schema;
mod validate;
mod yaml;

pub use csap_apidoc_derive::ApiType;
pub use doc::{Doc, DocBuilder, Endpoint, FieldCheck, Snapshot, Wrapper};
pub use filter::{compile_mask, prune, Node, PruneError};
pub use json::{marshal_csap, result_json};
pub use model::*;
pub use op::{GroupInfo, Op};
pub use patterns::{Pattern, PATTERNS};
pub use protocol::Reply;
pub use rules::{
    camel_path, lookup, merge, to_camel, to_underline, underline_path, FieldRule, Loaded,
    MemoryRules, MethodRules, RuleSource, Rules, ValidateRule,
};
pub use schema::{generic_name, ApiType, Field, Shape, StructShape, TypeInfo};
pub use validate::{Mode, Rejection, RequestData, TipType, Validator, Violation};
pub use yaml::YamlDir;
