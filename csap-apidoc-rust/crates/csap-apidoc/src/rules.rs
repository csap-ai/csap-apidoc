//! 字段规则,与 Java `method-field.yaml` / Go `strategy` 一致。

use std::collections::BTreeMap;
use std::sync::{Arc, RwLock};

use serde::{Deserialize, Serialize};

/// 一条请求参数校验规则。
#[derive(Serialize, Deserialize, Clone, Default, Debug)]
#[serde(default)]
pub struct ValidateRule {
    #[serde(rename = "type")]
    pub kind: String,
    pub pattern: String,
    pub code: String,
    pub message: String,
    pub descr: String,
    pub level: i64,
}

/// 一个字段的规则。路径用点号分隔:请求参数为 `<参数名>.<字段>`,返回字段如 `data.rows.id`。
/// `None` 表示该来源没有配置,合并时不覆盖前面的值。
#[derive(Deserialize, Clone, Default, Debug)]
#[serde(default, rename_all = "camelCase")]
pub struct FieldRule {
    pub description: Option<String>,
    pub required: Option<bool>,
    /// 返回字段:是否输出。
    pub include: Option<bool>,
    /// 文档中隐藏。
    pub hidden: Option<bool>,
    pub param_type: Option<String>,
    pub example: Option<String>,
    pub validate: Option<Vec<ValidateRule>>,
}

/// 一个接口的全部字段规则。
#[derive(Deserialize, Clone, Default, Debug)]
#[serde(default, rename_all = "camelCase")]
pub struct MethodRules {
    pub request: Option<BTreeMap<String, Option<FieldRule>>>,
    pub response: Option<BTreeMap<String, Option<FieldRule>>>,
    /// 接口状态覆盖:DEFAULT / FINISH / DEPRECATED,其他值忽略。
    pub status: Option<String>,
    pub status_note: Option<String>,
}

/// 键为 `分组名.接口名`,与 Java 的 `className.methodName` 一致。
pub type Rules = BTreeMap<String, MethodRules>;

pub(crate) type FieldRules = Option<BTreeMap<String, Option<FieldRule>>>;

/// 一次加载的结果。单个来源(文件)出错时,其余照常返回。
#[derive(Default)]
pub struct Loaded {
    pub rules: Rules,
    pub errors: Vec<String>,
}

/// 规则来源。
pub trait RuleSource: Send + Sync + 'static {
    fn load(&self) -> Loaded;

    /// 内容变化时返回值跟着变,用于热加载。`None` 表示不支持。
    fn signature(&self) -> Option<String> {
        None
    }
}

/// 内存里的规则,用于测试,或在代码里直接下发规则。
#[derive(Clone, Default)]
pub struct MemoryRules(Arc<RwLock<(Rules, u64)>>);

impl MemoryRules {
    pub fn new(rules: Rules) -> Self {
        MemoryRules(Arc::new(RwLock::new((rules, 0))))
    }

    /// 从 `method-field.yaml` 格式的文本解析。
    pub fn from_yaml(text: &str) -> Result<Self, String> {
        Ok(Self::new(crate::yaml::parse(text)?.into_iter().fold(
            Rules::new(),
            |mut all, (group, methods)| {
                for (name, mr) in methods {
                    all.insert(format!("{group}.{name}"), mr);
                }
                all
            },
        )))
    }

    pub fn set(&self, key: &str, rules: MethodRules) {
        let mut g = self.0.write().unwrap_or_else(|e| e.into_inner());
        g.0.insert(key.to_string(), rules);
        g.1 += 1;
    }
}

impl RuleSource for MemoryRules {
    fn load(&self) -> Loaded {
        let g = self.0.read().unwrap_or_else(|e| e.into_inner());
        Loaded {
            rules: g.0.clone(),
            errors: Vec::new(),
        }
    }

    fn signature(&self) -> Option<String> {
        Some(
            self.0
                .read()
                .unwrap_or_else(|e| e.into_inner())
                .1
                .to_string(),
        )
    }
}

pub(crate) fn valid_status(s: &str) -> bool {
    matches!(s, "DEFAULT" | "FINISH" | "DEPRECATED")
}

/// 按顺序合并多个来源,后面的覆盖前面的。
pub fn merge(all: impl IntoIterator<Item = Rules>) -> Rules {
    let mut out = Rules::new();
    for rules in all {
        for (key, mr) in rules {
            let cur = out.entry(key).or_default();
            merge_fields(&mut cur.request, mr.request);
            merge_fields(&mut cur.response, mr.response);
            if mr.status.as_deref().is_some_and(valid_status) {
                cur.status = mr.status;
            }
            if mr.status_note.as_deref().is_some_and(|s| !s.is_empty()) {
                cur.status_note = mr.status_note;
            }
        }
    }
    out
}

fn merge_fields(dst: &mut FieldRules, src: FieldRules) {
    let Some(src) = src else { return };
    let dst = dst.get_or_insert_with(BTreeMap::new);
    for (path, rule) in src {
        let cur = dst
            .entry(path)
            .or_default()
            .get_or_insert_with(FieldRule::default);
        let Some(r) = rule else { continue };
        macro_rules! take {
            ($($f:ident),+) => {$( if r.$f.is_some() { cur.$f = r.$f; } )+};
        }
        take!(
            description,
            required,
            include,
            hidden,
            param_type,
            example,
            validate
        );
    }
}

/// 按路径查规则,依次尝试原样、各段转下划线、各段转驼峰。
pub fn lookup<'a>(rules: &'a FieldRules, path: &str) -> Option<&'a FieldRule> {
    static EMPTY: std::sync::OnceLock<FieldRule> = std::sync::OnceLock::new();
    let m = rules.as_ref()?;
    let found = m
        .get(path)
        .or_else(|| m.get(&underline_path(path)))
        .or_else(|| m.get(&camel_path(path)))?;
    // YAML 里只写了键、没有内容时是一条空规则
    Some(
        found
            .as_ref()
            .unwrap_or_else(|| EMPTY.get_or_init(FieldRule::default)),
    )
}

/// `data.rows.leagueId` -> `data.rows.league_id`
pub fn underline_path(path: &str) -> String {
    path.split('.')
        .map(to_underline)
        .collect::<Vec<_>>()
        .join(".")
}

/// `data.rows.league_id` -> `data.rows.leagueId`
pub fn camel_path(path: &str) -> String {
    path.split('.').map(to_camel).collect::<Vec<_>>().join(".")
}

/// 与 Hutool `StrUtil.toUnderlineCase` 一致:leagueId -> league_id,userID -> user_id。
pub fn to_underline(s: &str) -> String {
    let chars: Vec<char> = s.chars().collect();
    let mut out = String::with_capacity(s.len());
    for (i, &c) in chars.iter().enumerate() {
        if c.is_uppercase() {
            if i > 0 {
                let prev = chars[i - 1];
                let next_lower = chars.get(i + 1).is_some_and(|n| n.is_lowercase());
                if prev != '_'
                    && (prev.is_lowercase()
                        || prev.is_numeric()
                        || (prev.is_uppercase() && next_lower))
                {
                    out.push('_');
                }
            }
            out.extend(c.to_lowercase());
        } else {
            out.push(c);
        }
    }
    out
}

/// 与 Hutool `StrUtil.toCamelCase` 一致:league_id -> leagueId。不含下划线时原样返回。
pub fn to_camel(s: &str) -> String {
    if !s.contains('_') {
        return s.to_string();
    }
    let mut out = String::with_capacity(s.len());
    let mut up = false;
    for c in s.chars() {
        if c == '_' {
            up = !out.is_empty();
        } else if up {
            out.extend(c.to_uppercase());
            up = false;
        } else {
            out.extend(c.to_lowercase());
        }
    }
    out
}
