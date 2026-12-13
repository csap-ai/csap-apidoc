//! 文档接口 `/csap/apidoc*`,返回内容与 Java、Go 版一致。与 Web 框架无关。

use serde::Serialize;

use crate::doc::Doc;
use crate::{json::marshal_csap, result_json};
use crate::{ApiInfo, Controller, Method, Model, Parameter, ValidateAttribute};

/// 文档接口的响应。
pub struct Reply {
    pub status: u16,
    pub content_type: Option<&'static str>,
    pub body: String,
}

const JSON_UTF8: &str = "application/json;charset=UTF-8";

fn result(data: &str) -> Reply {
    Reply {
        status: 200,
        content_type: Some(JSON_UTF8),
        body: result_json("0", "成功", Some(data)),
    }
}

fn param(query: &str, name: &str) -> Option<String> {
    form_urlencoded::parse(query.as_bytes())
        .find(|(k, _)| k == name)
        .map(|(_, v)| v.into_owned())
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ParentResponse<'a> {
    api_info: &'a ApiInfo,
    api_list: Vec<ParentModel<'a>>,
    global_api_list: &'a [Controller],
    groups: &'a [String],
    versions: &'a [String],
}

#[derive(Serialize)]
struct ParentModel<'a> {
    children: Vec<MethodModel<'a>>,
    key: &'a str,
    title: &'a str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct MethodModel<'a> {
    is_leaf: bool,
    key: &'a str,
    method: &'a str,
    path: String,
    title: &'a str,
    #[serde(rename = "type")]
    kind: &'a str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct MethodResponse<'a> {
    description: &'a str,
    headers: Vec<HeaderModel<'a>>,
    method: &'a str,
    methods: &'a [String],
    param_type: &'a str,
    patch: String,
    request: Vec<RequestModel<'a>>,
    response: Vec<RequestModel<'a>>,
    tags: &'a [String],
    title: &'a str,
}

#[derive(Serialize)]
struct HeaderModel<'a> {
    description: &'a str,
    example: &'a str,
    key: &'a str,
    required: bool,
    value: &'a str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct RequestModel<'a> {
    children: Vec<RequestModel<'a>>,
    data_type: &'a str,
    default_value: &'a str,
    description: &'a str,
    example: &'a str,
    extend_descr: &'a Option<Vec<std::collections::BTreeMap<String, String>>>,
    key: &'a str,
    model_type: &'a Option<String>,
    name: &'a str,
    param_type: &'a str,
    required: bool,
    validate: &'a Option<Vec<ValidateAttribute>>,
    value: &'a str,
}

fn first(items: &[String]) -> &str {
    items.first().map_or("GET", String::as_str)
}

fn method_path(m: &Method) -> String {
    let slash = |p: &str| {
        if p.is_empty() || p.starts_with('/') {
            p.to_string()
        } else {
            format!("/{p}")
        }
    };
    let api = m.api_path.first().map_or("", String::as_str);
    let rest = m.paths.first().map_or("", String::as_str);
    slash(api) + &slash(rest)
}

fn flatten(models: &[Model]) -> Vec<RequestModel<'_>> {
    models.iter().flat_map(|m| params(&m.parameters)).collect()
}

fn params(ps: &[Parameter]) -> Vec<RequestModel<'_>> {
    ps.iter()
        .map(|p| RequestModel {
            children: p
                .children
                .as_ref()
                .map(|c| params(&c.parameters))
                .unwrap_or_default(),
            data_type: &p.data_type,
            default_value: &p.default_value,
            description: &p.description,
            example: &p.example,
            extend_descr: &p.extend_descr,
            key: &p.key,
            model_type: &p.model_type,
            name: &p.name,
            param_type: if p.param_type.is_empty() {
                crate::param_type::DEFAULT
            } else {
                &p.param_type
            },
            required: p.required,
            validate: &p.validate,
            value: &p.value,
        })
        .collect()
}

/// UTC 时间,Spring 错误体的格式。
fn iso_now() -> String {
    let ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or_default();
    let (secs, ms) = (ms / 1000, ms % 1000);
    let (days, rem) = (secs / 86400, secs % 86400);
    // civil_from_days(Howard Hinnant 的算法)
    let z = days + 719_468;
    let era = z / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = yoe + era * 400 + i64::from(month <= 2);
    format!(
        "{year:04}-{month:02}-{day:02}T{:02}:{:02}:{:02}.{ms:03}+00:00",
        rem / 3600,
        rem % 3600 / 60,
        rem % 60
    )
}

impl Doc {
    /// `GET /csap/apidoc[?flush=true]`:全量文档。
    pub fn serve_doc(&self, query: &str) -> Reply {
        if param(query, "flush").as_deref() == Some("true") {
            let _ = self.refresh();
        }
        result(self.snapshot().data())
    }

    /// `GET /csap/apidoc/parent`:树形菜单。
    pub fn serve_parent(&self) -> Reply {
        let snap = self.snapshot();
        let doc = &snap.doc;
        let response = ParentResponse {
            api_info: &doc.api_info,
            api_list: doc
                .api_list
                .iter()
                .map(|c| ParentModel {
                    title: &c.value,
                    key: &c.name,
                    children: c
                        .method_list
                        .iter()
                        .map(|m| MethodModel {
                            is_leaf: true,
                            key: &m.key,
                            method: first(&m.methods),
                            path: method_path(m),
                            title: &m.value,
                            kind: &c.protocols,
                        })
                        .collect(),
                })
                .collect(),
            global_api_list: &doc.global_api_list,
            groups: &doc.groups,
            versions: &doc.versions,
        };
        result(&marshal_csap(&response, 1, "$.data"))
    }

    /// `GET /csap/apidoc/method?name=&key=`:单个接口详情。
    /// 与 Java 一致:缺参数回 400(Spring 格式),找不到接口回 200 空内容。
    pub fn serve_method(&self, query: &str) -> Reply {
        let (Some(name), Some(key)) = (param(query, "name"), param(query, "key")) else {
            return Reply {
                status: 400,
                content_type: Some("application/json"),
                body: format!(
                    "{{\"error\":\"Bad Request\",\"path\":\"/csap/apidoc/method\",\"status\":400,\"timestamp\":\"{}\"}}\n",
                    iso_now()
                ),
            };
        };
        let snap = self.snapshot();
        let found = snap
            .doc
            .api_list
            .iter()
            .find(|c| c.name == name)
            .and_then(|c| c.method_list.iter().find(|m| m.key == key));
        let Some(m) = found else {
            return Reply {
                status: 200,
                content_type: None,
                body: String::new(),
            };
        };
        let response = MethodResponse {
            description: &m.description,
            headers: m
                .method_headers
                .iter()
                .map(|h| HeaderModel {
                    description: &h.description,
                    example: &h.example,
                    key: &h.key,
                    required: h.required,
                    value: &h.value,
                })
                .collect(),
            method: first(&m.methods),
            methods: &m.methods,
            param_type: &m.param_type,
            patch: method_path(m),
            request: flatten(&m.request),
            response: flatten(&m.response),
            tags: &m.tags,
            title: &m.value,
        };
        result(&marshal_csap(&response, 1, "$.data"))
    }

    /// `GET /csap/apidoc/{name}[?key=]`:不带 key 时返回全量文档(与 Java 一致);
    /// 带 key 时 apiList 只保留该分组,methodList 只保留该接口。
    pub fn serve_by_name(&self, name: &str, query: &str) -> Reply {
        let snap = self.snapshot();
        let key = param(query, "key").unwrap_or_default();
        if key.trim().is_empty() {
            return result(snap.data());
        }
        let mut doc = snap.doc.clone();
        doc.api_list.retain(|c| c.name == name);
        for c in &mut doc.api_list {
            c.method_list.retain(|m| m.key == key);
        }
        result(&marshal_csap(&doc, 1, "$.data"))
    }
}
