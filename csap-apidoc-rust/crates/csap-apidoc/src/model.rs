//! 文档协议的数据结构,与 Java 的 `ai.csap.apidoc.model` / Go 版 `model` 一一对应。
//! `None` 在 Java 里是 null,输出时省略。

use serde::Serialize;
use std::collections::BTreeMap;

/// 对应 Java `ParamType`。
pub mod param_type {
    pub const PATH: &str = "PATH";
    pub const QUERY: &str = "QUERY";
    pub const BODY: &str = "BODY";
    pub const FORM_DATA: &str = "FORM_DATA";
    pub const HEADER: &str = "HEADER";
    pub const FORM: &str = "FORM";
    pub const DEFAULT: &str = "DEFAULT";
}

/// 对应 Java `ModelType`。
pub mod model_type {
    pub const OBJECT: &str = "OBJECT";
    pub const ARRAY: &str = "ARRAY";
    pub const T_OBJECT: &str = "T_OBJECT";
    pub const BASE_DATA: &str = "BASE_DATA";
}

/// 对应 Java `ApiStatus`。
pub mod status {
    pub const DEFAULT: &str = "DEFAULT";
    pub const FINISH: &str = "FINISH";
    pub const DEPRECATED: &str = "DEPRECATED";
}

#[derive(Serialize, Clone, Default, Debug)]
pub struct Contact {
    pub email: String,
    pub name: String,
    pub url: String,
}

#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct ApiInfo {
    pub authorization_type: String,
    pub contact: Option<Contact>,
    pub description: String,
    pub license: String,
    pub license_url: String,
    pub service_url: String,
    pub title: String,
    pub version: String,
}

impl Default for ApiInfo {
    /// 与 Java 默认配置相同。
    fn default() -> Self {
        ApiInfo {
            authorization_type: "OAUTH_2".into(),
            contact: Some(Contact::default()),
            description: "Api Documentation".into(),
            license: "Apache 2.0".into(),
            license_url: "http://www.apache.org/licenses/LICENSE-2.0".into(),
            service_url: "urn:tos".into(),
            title: "Api Documentation".into(),
            version: "1.0".into(),
        }
    }
}

#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Response {
    pub api_info: ApiInfo,
    pub api_list: Vec<Controller>,
    pub doc_enum_list: Vec<serde_json::Value>,
    pub global_api_list: Vec<Controller>,
    pub groups: Vec<String>,
    pub versions: Vec<String>,
}

#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Controller {
    pub description: String,
    pub group: Vec<String>,
    pub hidden: bool,
    pub hidden_method: Vec<String>,
    pub method_list: Vec<Method>,
    pub name: String,
    pub path: Option<Vec<String>>,
    pub position: i32,
    pub protocols: String,
    pub search: Vec<String>,
    pub show_method: Vec<String>,
    pub simple_name: String,
    pub status: String,
    pub tags: Vec<String>,
    pub value: String,
    pub version: Vec<String>,
}

#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Method {
    pub api_path: Vec<String>,
    pub class_name: String,
    pub description: String,
    pub global_header_hints: Vec<serde_json::Value>,
    pub group: Vec<String>,
    pub hidden: bool,
    pub key: String,
    pub method_headers: Vec<MethodHeader>,
    pub methods: Vec<String>,
    pub name: String,
    pub param_names: Vec<String>,
    pub param_type: String,
    pub param_types: Vec<String>,
    pub paths: Vec<String>,
    pub request: Vec<Model>,
    pub response: Vec<Model>,
    pub search: Vec<String>,
    pub simple_name: String,
    pub status: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub status_note: String,
    pub tags: Vec<String>,
    pub value: String,
    pub version: Vec<String>,
}

#[derive(Serialize, Clone, Debug)]
pub struct MethodHeader {
    pub description: String,
    pub example: String,
    pub hidden: bool,
    pub key: String,
    pub position: i32,
    pub required: bool,
    pub value: String,
}

/// 一个请求参数(方法参数)或一个返回类型。
#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Model {
    pub description: Option<String>,
    /// 单值参数的节点没有 `group`、`version`(与 Go 版一致)。
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub group: Vec<String>,
    pub method_param_name: Option<String>,
    pub model_type: String,
    pub name: String,
    pub parameters: Vec<Parameter>,
    pub value: Option<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub version: Vec<String>,
}

/// 一个字段。Java 里 `parameters` 与 `children.parameters` 是同一个列表,
/// 这里只存在 `children` 里,输出时再补上引用(见 `marshal_csap`)。
#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Parameter {
    pub children: Option<Box<Model>>,
    pub data_type: String,
    pub decimals: i32,
    pub default_value: String,
    pub description: String,
    pub example: String,
    pub extend_descr: Option<Vec<BTreeMap<String, String>>>,
    pub group: Vec<String>,
    pub hidden: bool,
    pub key: String,
    pub key_name: String,
    pub length: i32,
    pub long_data_type: Option<String>,
    pub model_type: Option<String>,
    pub name: String,
    pub param_type: String,
    pub position: i32,
    pub required: bool,
    pub validate: Option<Vec<ValidateAttribute>>,
    pub value: String,
    pub version: Vec<String>,
}

#[derive(Serialize, Clone, Debug)]
pub struct ValidateAttribute {
    pub code: String,
    pub descr: String,
    pub level: i64,
    pub message: String,
    pub pattern: String,
    #[serde(rename = "type")]
    pub kind: String,
}
