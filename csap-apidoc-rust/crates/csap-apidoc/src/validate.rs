//! 请求参数校验,行为与 Go 版 `validate` 一致(见 `docs/design/1.4.0-validation-alignment.md`),
//! 黄金用例 `docs/conformance/validation-cases.json` 三种实现共用。

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use http::HeaderMap;
use regex::Regex;
use serde_json::value::RawValue;

use crate::doc::{Doc, Endpoint, FieldCheck};
use crate::patterns::compile;
use crate::rules::{to_camel, to_underline, ValidateRule};
use crate::{param_type, result_json};

/// 校验模式。
#[derive(Clone, Copy, Default, PartialEq, Eq, Debug)]
pub enum Mode {
    /// 不校验(默认)。
    #[default]
    Off,
    /// 观察:校验并记录,但放行请求。
    Observe,
    /// 拦截:失败时直接返回错误,不进业务 handler。
    Enforce,
}

/// 错误信息格式,与 Java `ValidationTipType` 一致。
#[derive(Clone, Copy, Default, PartialEq, Eq, Debug)]
pub enum TipType {
    /// 字段%s,%s(字段名,message)
    #[default]
    Tip1,
    /// 字段%s%s
    Tip11,
    /// %s,%s(字段名,message)
    Tip2,
    Tip22,
    /// %s,%s(字段说明,message)
    Tip3,
    Tip33,
    /// 只有 message
    Tip31,
}

/// 一次校验失败。
#[derive(Clone, Debug)]
pub struct Violation {
    /// 接口规则的键。
    pub endpoint: String,
    /// 请求体字段为规则路径(如 `request.items.name`),单值参数为参数名。
    pub field: String,
    /// 失败的规则类型:Required / NotNull / NotEmpty / Pattern / Type / …
    pub rule: String,
    pub code: String,
    pub message: String,
    pub mode: Mode,
}

/// 拦截时返回的响应。
pub struct Rejection {
    pub status: u16,
    pub content_type: String,
    pub body: Vec<u8>,
}

/// 校验需要的请求内容。
pub struct RequestData<'a> {
    /// 原始查询串,不带 `?`。
    pub query: &'a str,
    pub headers: &'a HeaderMap,
    /// 路径参数(已解码)。
    pub path_params: &'a [(String, String)],
    /// 请求体;`None` 表示不校验请求体(没读、超过上限、multipart)。
    pub body: Option<&'a [u8]>,
}

type CustomRule = Box<dyn Fn(Option<&str>, &ValidateRule) -> bool + Send + Sync>;
type OnViolation = Box<dyn Fn(&Violation) + Send + Sync>;
type Respond = Box<dyn Fn(&Violation) -> Rejection + Send + Sync>;

/// 请求参数校验器。规则来自 [`Doc`] 的当前快照,规则变更后自动生效。
pub struct Validator {
    doc: Doc,
    mode: Mode,
    endpoints: HashMap<String, Mode>,
    tip_type: TipType,
    max_body_bytes: usize,
    required_code: String,
    required_message: String,
    on_violation: Option<OnViolation>,
    respond: Option<Respond>,
    custom: HashMap<String, CustomRule>,
    cache: Mutex<HashMap<String, Arc<Regex>>>,
}

/// 取到的一个值。`Missing` 对应 Java 的 null(没传,或 JSON 里是 null)。
#[derive(Debug)]
enum Value {
    Missing,
    Str(String),
    /// 保留原文,正则按原文匹配。
    Num(String),
    Bool(bool),
    Array(usize, String),
    Object(usize, String),
}

impl Value {
    fn text(&self) -> &str {
        match self {
            Value::Missing => "",
            Value::Str(s) | Value::Num(s) | Value::Array(_, s) | Value::Object(_, s) => s,
            Value::Bool(true) => "true",
            Value::Bool(false) => "false",
        }
    }

    fn is_missing(&self) -> bool {
        matches!(self, Value::Missing)
    }

    fn is_empty(&self) -> bool {
        match self {
            Value::Missing => true,
            Value::Str(s) => s.is_empty(),
            Value::Array(n, _) | Value::Object(n, _) => *n == 0,
            _ => false,
        }
    }

    fn from_json(raw: &RawValue) -> Value {
        let text = raw.get();
        match text.as_bytes().first() {
            Some(b'n') => Value::Missing,
            Some(b't') => Value::Bool(true),
            Some(b'f') => Value::Bool(false),
            Some(b'"') => serde_json::from_str(text).map_or(Value::Missing, Value::Str),
            Some(b'[' | b'{') => match serde_json::from_str::<serde_json::Value>(text) {
                Ok(serde_json::Value::Array(a)) => {
                    Value::Array(a.len(), serde_json::Value::Array(a).to_string())
                }
                Ok(serde_json::Value::Object(o)) => {
                    Value::Object(o.len(), serde_json::Value::Object(o).to_string())
                }
                // 嵌套过深解析不了:当作非空
                _ => Value::Array(1, text.to_string()),
            },
            _ => Value::Num(text.to_string()),
        }
    }
}

/// 数组嵌套超过这个层数不再展开(每层要重新解析一遍,防止构造的深层数组放大开销)。
const MAX_ARRAY_DEPTH: usize = 16;

fn expand<'a>(raw: &'a RawValue, depth: usize, out: &mut Vec<&'a RawValue>) {
    if raw.get().starts_with('[') && depth < MAX_ARRAY_DEPTH {
        if let Ok(items) = serde_json::from_str::<Vec<&RawValue>>(raw.get()) {
            for item in items {
                expand(item, depth + 1, out);
            }
            return;
        }
    }
    out.push(raw);
}

/// 沿 JSON 路径取值,经过数组时展开每个元素。上级对象不存在时不校验下级。
fn lookup_body(root: &RawValue, path: &[String]) -> Vec<Value> {
    let mut current = vec![root];
    let mut out = Vec::new();
    for (i, seg) in path.iter().enumerate() {
        let last = i + 1 == path.len();
        let mut next = Vec::new();
        for c in current {
            let mut items = Vec::new();
            expand(c, 0, &mut items);
            for item in items {
                let Ok(obj) = serde_json::from_str::<HashMap<String, &RawValue>>(item.get()) else {
                    continue;
                };
                let found = obj
                    .get(seg)
                    .or_else(|| obj.get(&to_underline(seg)))
                    .or_else(|| obj.get(&to_camel(seg)))
                    .filter(|v| v.get() != "null");
                match found {
                    Some(v) => next.push(*v),
                    None if last => out.push(Value::Missing),
                    None => {}
                }
            }
        }
        current = next;
    }
    out.extend(current.into_iter().map(Value::from_json));
    out
}

fn first<'a>(pairs: &'a [(String, String)], name: &str) -> Option<&'a str> {
    pairs
        .iter()
        .find(|(k, _)| k == name)
        .map(|(_, v)| v.as_str())
}

fn parse_pairs(input: &[u8]) -> Vec<(String, String)> {
    form_urlencoded::parse(input).into_owned().collect()
}

fn str_value(v: Option<&str>) -> Value {
    v.map_or(Value::Missing, |s| Value::Str(s.to_string()))
}

fn type_ok(data_type: &str, value: &Value) -> bool {
    let s = match value {
        Value::Str(s) => {
            let s = s.trim();
            if s.is_empty() {
                return true; // 空串交给必填规则
            }
            s
        }
        Value::Num(s) => s,
        Value::Bool(_) => return data_type == "Boolean",
        _ => return false,
    };
    match data_type {
        "Integer" => s.parse::<i32>().is_ok(),
        "Long" => s.parse::<i64>().is_ok(),
        "Double" | "Float" => s.parse::<f64>().is_ok(),
        "Boolean" => matches!(
            s,
            "1" | "t"
                | "T"
                | "TRUE"
                | "true"
                | "True"
                | "0"
                | "f"
                | "F"
                | "FALSE"
                | "false"
                | "False"
        ),
        _ => true,
    }
}

/// `"1,20"`、`"1,"`(不限上限)、`"5"`(恰好 5)。
fn parse_range(p: &str) -> Option<(usize, Option<usize>)> {
    match p.split_once(',') {
        None => p.trim().parse().ok().map(|n| (n, Some(n))),
        Some((lo, hi)) => {
            let lo = lo.trim().parse().ok()?;
            let hi = hi.trim();
            if hi.is_empty() {
                Some((lo, None))
            } else {
                Some((lo, Some(hi.parse().ok()?)))
            }
        }
    }
}

impl Validator {
    pub fn new(doc: Doc) -> Self {
        Validator {
            doc,
            mode: Mode::Off,
            endpoints: HashMap::new(),
            tip_type: TipType::Tip1,
            max_body_bytes: 1 << 20,
            required_code: "400".into(),
            required_message: "不能为空".into(),
            on_violation: None,
            respond: None,
            custom: HashMap::new(),
            cache: Mutex::default(),
        }
    }

    /// 全局模式,默认 [`Mode::Off`]。
    pub fn mode(mut self, mode: Mode) -> Self {
        self.mode = mode;
        self
    }

    /// 按接口(`分组.接口`)覆盖全局模式。
    pub fn endpoint_mode(mut self, key: impl Into<String>, mode: Mode) -> Self {
        self.endpoints.insert(key.into(), mode);
        self
    }

    pub fn tip_type(mut self, tip_type: TipType) -> Self {
        self.tip_type = tip_type;
        self
    }

    /// 为校验读取请求体的上限,默认 1MB;超过时跳过请求体里的字段。
    pub fn max_body_bytes(mut self, n: usize) -> Self {
        self.max_body_bytes = n;
        self
    }

    /// 只配了必填、没配校验规则时的错误码和信息,默认 `400` / `不能为空`。
    pub fn required(mut self, code: impl Into<String>, message: impl Into<String>) -> Self {
        self.required_code = code.into();
        self.required_message = message.into();
        self
    }

    /// 校验失败时调用(观察、拦截都会调用),默认记一条 `tracing` 警告。
    pub fn on_violation(mut self, f: impl Fn(&Violation) + Send + Sync + 'static) -> Self {
        self.on_violation = Some(Box::new(f));
        self
    }

    /// 拦截时的响应,默认与 Java 一致:HTTP 200 + `ApidocResult{code,message}`。
    pub fn respond(mut self, f: impl Fn(&Violation) -> Rejection + Send + Sync + 'static) -> Self {
        self.respond = Some(Box::new(f));
        self
    }

    /// 注册自定义规则,规则的 `type` 填 `name` 即可使用。值为 `None` 表示没传。
    pub fn rule(
        mut self,
        name: impl Into<String>,
        f: impl Fn(Option<&str>, &ValidateRule) -> bool + Send + Sync + 'static,
    ) -> Self {
        self.custom.insert(name.into(), Box::new(f));
        self
    }

    pub fn doc(&self) -> &Doc {
        &self.doc
    }

    pub fn body_limit(&self) -> usize {
        self.max_body_bytes
    }

    fn mode_for(&self, key: &str) -> Mode {
        self.endpoints.get(key).copied().unwrap_or(self.mode)
    }

    /// 这条路由需要校验时返回它的接口信息。
    pub fn endpoint(&self, method: &str, route: &str) -> Option<Arc<Endpoint>> {
        self.doc
            .snapshot()
            .endpoint(method, route)
            .filter(|ep| !ep.checks.is_empty() && self.mode_for(&ep.key) != Mode::Off)
    }

    /// 校验并按模式处理;`Err` 是要返回给调用方的响应。
    pub fn validate(&self, ep: &Endpoint, req: &RequestData) -> Result<(), Rejection> {
        let Some(mut violation) = self.check(&ep.key, &ep.checks, req) else {
            return Ok(());
        };
        violation.mode = self.mode_for(&ep.key);
        match &self.on_violation {
            Some(f) => f(&violation),
            None => tracing::warn!(
                endpoint = %violation.endpoint,
                field = %violation.field,
                rule = %violation.rule,
                code = %violation.code,
                mode = ?violation.mode,
                "apidoc: request validation failed: {}",
                violation.message
            ),
        }
        if violation.mode != Mode::Enforce {
            return Ok(());
        }
        Err(match &self.respond {
            Some(f) => f(&violation),
            None => Rejection {
                status: 200,
                content_type: "application/json;charset=UTF-8".into(),
                body: result_json(&violation.code, &violation.message, None).into_bytes(),
            },
        })
    }

    /// 按校验项检查请求,返回第一条失败。不看模式。
    pub fn check(
        &self,
        endpoint: &str,
        checks: &[FieldCheck],
        req: &RequestData,
    ) -> Option<Violation> {
        let query = parse_pairs(req.query.as_bytes());
        let content_type = req
            .headers
            .get(http::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.split(';').next())
            .map(|v| v.trim().to_ascii_lowercase())
            .unwrap_or_default();
        let is_form = content_type == "application/x-www-form-urlencoded";
        let body = req
            .body
            .filter(|_| !content_type.starts_with("multipart/"))
            .filter(|b| !b.iter().all(u8::is_ascii_whitespace));
        let form = body.filter(|_| is_form).map(parse_pairs);
        let json: Option<&RawValue> = body.filter(|_| !is_form).and_then(|b| {
            serde_json::Deserializer::from_slice(b)
                .into_iter::<&RawValue>()
                .next()?
                .ok()
        });

        for c in checks {
            let values = match c.location.as_str() {
                param_type::PATH => vec![str_value(
                    first(req.path_params, &c.name).filter(|s| !s.is_empty()),
                )],
                param_type::HEADER => vec![req
                    .headers
                    .get(c.name.as_str())
                    .map_or(Value::Missing, |v| {
                        Value::Str(String::from_utf8_lossy(v.as_bytes()).into_owned())
                    })],
                param_type::FORM | param_type::FORM_DATA => {
                    let from_form = form.as_deref().and_then(|f| first(f, &c.name));
                    vec![str_value(from_form.or_else(|| first(&query, &c.name)))]
                }
                param_type::BODY => match (json, &form) {
                    (Some(json), _) => lookup_body(json, &c.path),
                    // 表单提交时按参数名取
                    (None, Some(form)) => vec![str_value(first(form, &c.name))],
                    // 请求体不是 JSON 或超过上限,交给业务 handler 处理
                    (None, None) => continue,
                },
                _ => vec![str_value(first(&query, &c.name))],
            };
            for value in values {
                if let Some(v) = self.check_value(endpoint, c, &value) {
                    return Some(v);
                }
            }
        }
        None
    }

    fn check_value(&self, endpoint: &str, c: &FieldCheck, value: &Value) -> Option<Violation> {
        let fail = |rule: &str, code: &str, message: String| {
            Some(Violation {
                endpoint: endpoint.to_string(),
                field: if c.location != param_type::BODY && !c.name.is_empty() {
                    c.name.clone()
                } else {
                    c.field.clone()
                },
                rule: rule.to_string(),
                code: code.to_string(),
                message,
                mode: Mode::Off,
            })
        };
        if !c.data_type.is_empty() && !value.is_missing() && !type_ok(&c.data_type, value) {
            let mut message = "数据格式错误".to_string();
            if !c.remark.is_empty() && c.remark != c.field_name {
                message = format!("{},{message}", c.remark);
            }
            return fail("Type", "400", message);
        }
        if !c.required && value.is_missing() {
            return None; // 非必填且没传:不校验
        }
        if c.rules.is_empty() {
            if c.required && value.is_empty() {
                return fail(
                    "Required",
                    &self.required_code,
                    self.tip(c, &self.required_message),
                );
            }
            return None;
        }
        let mut rules: Vec<&ValidateRule> = c.rules.iter().collect();
        rules.sort_by_key(|r| r.level);
        for rule in rules {
            match self.run(rule, value) {
                Ok(true) => {}
                Ok(false) => {
                    let code = if rule.code.is_empty() {
                        "400"
                    } else {
                        &rule.code
                    };
                    let message = if rule.message.is_empty() {
                        &rule.descr
                    } else {
                        &rule.message
                    };
                    return fail(&rule.kind, code, self.tip(c, message));
                }
                Err(e) => tracing::error!(
                    endpoint,
                    field = %c.field,
                    rule = %rule.kind,
                    "apidoc: bad validate rule: {e}"
                ),
            }
        }
        None
    }

    fn tip(&self, c: &FieldCheck, message: &str) -> String {
        let (name, remark) = (&c.field_name, &c.remark);
        match self.tip_type {
            TipType::Tip1 => format!("字段{name},{message}"),
            TipType::Tip11 => format!("字段{name}{message}"),
            TipType::Tip2 => format!("{name},{message}"),
            TipType::Tip22 => format!("{name}{message}"),
            TipType::Tip3 => format!("{remark},{message}"),
            TipType::Tip33 => format!("{remark}{message}"),
            TipType::Tip31 => message.to_string(),
        }
    }

    fn regex(&self, pattern: &str) -> Result<Arc<Regex>, String> {
        let mut cache = self.cache.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(re) = cache.get(pattern) {
            return Ok(re.clone());
        }
        let re = Arc::new(compile(pattern).map_err(|e| e.to_string())?);
        cache.insert(pattern.to_string(), re.clone());
        Ok(re)
    }

    fn run(&self, rule: &ValidateRule, value: &Value) -> Result<bool, String> {
        let kind = rule.kind.to_ascii_lowercase();
        let missing = value.is_missing();
        Ok(match kind.as_str() {
            "notnull" => !missing,
            "notblank" => match value {
                Value::Str(s) => !s.trim().is_empty(),
                v => !v.is_empty(),
            },
            "notempty" => !value.is_empty(),
            // 与 Java 一致:null 不做正则等校验
            "pattern" => missing || self.regex(&rule.pattern)?.is_match(value.text()),
            "min" | "max" => {
                if missing {
                    return Ok(true);
                }
                let bound: f64 = rule.pattern.trim().parse().map_err(|_| {
                    format!("{} 的 pattern 应为数字: {:?}", rule.kind, rule.pattern)
                })?;
                match value.text().parse::<f64>() {
                    Ok(n) if kind == "min" => n >= bound,
                    Ok(n) => n <= bound,
                    Err(_) => false,
                }
            }
            "length" | "size" => {
                if missing {
                    return Ok(true);
                }
                let (lo, hi) = parse_range(&rule.pattern).ok_or_else(|| {
                    format!("length 的 pattern 应为 \"最小,最大\": {:?}", rule.pattern)
                })?;
                let n = match value {
                    Value::Array(n, _) | Value::Object(n, _) => *n,
                    v => v.text().chars().count(),
                };
                n >= lo && hi.is_none_or(|hi| n <= hi)
            }
            "enum" => missing || rule.pattern.split(',').any(|e| e.trim() == value.text()),
            _ => match self.custom.get(&rule.kind) {
                Some(f) => f((!missing).then(|| value.text()), rule),
                None => return Err(format!("未知的校验类型 {:?}", rule.kind)),
            },
        })
    }
}
