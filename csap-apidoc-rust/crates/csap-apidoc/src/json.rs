//! 按 Java 版 fastjson 的格式输出 JSON(与 Go 版 `model.MarshalCsap` 一致):
//! tab 缩进、冒号后无空格、对象键按字母序、省略 null、基本类型数组写在一行
//! (`methods`、`paramNames` 除外)、参数节点的 `parameters` 写成指向 `children.parameters` 的 `$ref`。

use serde::Serialize;
use serde_json::{Map, Value};

/// `path` 是 `value` 在整个输出里的 JSONPath,用于生成 `$ref`;顶层为 `$`,`ApidocResult.data` 为 `$.data`。
pub fn marshal_csap<T: Serialize>(value: &T, depth: usize, path: &str) -> String {
    let tree = serde_json::to_value(value).unwrap_or(Value::Null);
    let mut out = String::new();
    write_value(&mut out, &tree, depth, "", path);
    out
}

/// Java `ApidocResult` 外层。`data` 是按 `depth = 1` 编码好的片段。
pub fn result_json(code: &str, message: &str, data: Option<&str>) -> String {
    let time = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or_default();
    let mut out = String::from("{\n\t\"code\":");
    push_string(&mut out, code);
    if let Some(data) = data {
        out.push_str(",\n\t\"data\":");
        out.push_str(data);
    }
    out.push_str(",\n\t\"language\":\"ZH\",\n\t\"message\":");
    push_string(&mut out, message);
    out.push_str(&format!(
        ",\n\t\"success\":{},\n\t\"time\":{time}\n}}",
        code == "0"
    ));
    out
}

fn push_string(out: &mut String, s: &str) {
    out.push_str(&Value::String(s.to_string()).to_string());
}

fn indent(out: &mut String, depth: usize) {
    out.extend(std::iter::repeat_n('\t', depth));
}

fn write_value(out: &mut String, v: &Value, depth: usize, key: &str, path: &str) {
    match v {
        Value::Object(m) => write_object(out, m, depth, path),
        Value::Array(a) => {
            if a.is_empty() {
                out.push_str("[]");
                return;
            }
            let inline = key != "methods"
                && key != "paramNames"
                && a.iter().all(|e| !e.is_object() && !e.is_array());
            if inline {
                out.push('[');
                for (i, e) in a.iter().enumerate() {
                    if i > 0 {
                        out.push(',');
                    }
                    write_value(out, e, depth, "", "");
                }
                out.push(']');
                return;
            }
            out.push_str("[\n");
            for (i, e) in a.iter().enumerate() {
                indent(out, depth + 1);
                write_value(out, e, depth + 1, "", &format!("{path}[{i}]"));
                if i + 1 < a.len() {
                    out.push(',');
                }
                out.push('\n');
            }
            indent(out, depth);
            out.push(']');
        }
        other => out.push_str(&other.to_string()),
    }
}

/// 有子节点的参数:`children` 是带 `parameters` 数组的对象(模型节点自己没有 `children`)。
fn ref_count(m: &Map<String, Value>) -> Option<usize> {
    m.get("children")?
        .get("parameters")?
        .as_array()
        .map(Vec::len)
}

fn write_object(out: &mut String, m: &Map<String, Value>, depth: usize, path: &str) {
    let refs = ref_count(m);
    let mut keys: Vec<&str> = m
        .iter()
        .filter(|(_, v)| !v.is_null())
        .map(|(k, _)| k.as_str())
        .collect();
    if refs.is_some() {
        keys.push("parameters");
    }
    if keys.is_empty() {
        out.push_str("{}");
        return;
    }
    keys.sort_unstable();
    out.push_str("{\n");
    for (i, k) in keys.iter().enumerate() {
        indent(out, depth + 1);
        push_string(out, k);
        out.push(':');
        match refs {
            Some(n) if *k == "parameters" => {
                write_refs(out, n, depth + 1, &format!("{path}.children.parameters"))
            }
            _ => write_value(out, &m[*k], depth + 1, k, &format!("{path}.{k}")),
        }
        if i + 1 < keys.len() {
            out.push(',');
        }
        out.push('\n');
    }
    indent(out, depth);
    out.push('}');
}

fn write_refs(out: &mut String, n: usize, depth: usize, base: &str) {
    if n == 0 {
        out.push_str("[]");
        return;
    }
    out.push_str("[\n");
    for i in 0..n {
        indent(out, depth + 1);
        out.push_str("{\"$ref\":");
        push_string(out, &format!("{base}[{i}]"));
        out.push('}');
        if i + 1 < n {
            out.push(',');
        }
        out.push('\n');
    }
    indent(out, depth);
    out.push(']');
}
