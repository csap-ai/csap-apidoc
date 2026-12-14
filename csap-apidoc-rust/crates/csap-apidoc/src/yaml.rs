//! 读取 `method-field.yaml` 规则目录,格式与 Java 相同:分组 → 接口 → request / response → 字段路径。
//! 目录下所有 `.yaml` / `.yml` 都加载;同一个分组出现在多个文件里时,按文件名排序以第一个为准。
//! 预览版只读:DevTools 写回规则在后续版本。

use std::collections::{BTreeMap, BTreeSet};
use std::path::PathBuf;
use std::time::UNIX_EPOCH;

use crate::rules::{Loaded, MethodRules, RuleSource};

type FileDoc = BTreeMap<String, BTreeMap<String, MethodRules>>;
/// 文件里分组、接口后面可以为空。
type RawDoc = Option<BTreeMap<String, Option<BTreeMap<String, Option<MethodRules>>>>>;

pub struct YamlDir {
    dir: PathBuf,
}

impl YamlDir {
    pub fn new(dir: impl Into<PathBuf>) -> Self {
        YamlDir { dir: dir.into() }
    }

    fn files(&self) -> std::io::Result<Vec<PathBuf>> {
        let entries = match std::fs::read_dir(&self.dir) {
            Ok(e) => e,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(e) => return Err(e),
        };
        let mut out: Vec<PathBuf> = entries
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| {
                let name = p.file_name().and_then(|n| n.to_str()).unwrap_or_default();
                !name.starts_with('.')
                    && (name.ends_with(".yaml") || name.ends_with(".yml"))
                    && p.is_file()
            })
            .collect();
        out.sort();
        Ok(out)
    }
}

pub(crate) fn parse(text: &str) -> Result<FileDoc, String> {
    if text.trim().is_empty() {
        return Ok(FileDoc::new());
    }
    let doc: RawDoc = serde_yaml::from_str(text).map_err(|e| e.to_string())?;
    Ok(doc
        .unwrap_or_default()
        .into_iter()
        // @ 开头的键是保留键(如 @templates),不是接口规则
        .filter(|(group, _)| !group.starts_with('@'))
        .map(|(group, methods)| {
            let methods = methods
                .unwrap_or_default()
                .into_iter()
                .map(|(name, mr)| (name, mr.unwrap_or_default()))
                .collect();
            (group, methods)
        })
        .collect())
}

impl RuleSource for YamlDir {
    fn load(&self) -> Loaded {
        let mut out = Loaded::default();
        let files = match self.files() {
            Ok(f) => f,
            Err(e) => {
                out.errors.push(format!("{}: {e}", self.dir.display()));
                return out;
            }
        };
        let mut seen = BTreeSet::new();
        for file in files {
            let doc = std::fs::read_to_string(&file)
                .map_err(|e| e.to_string())
                .and_then(|t| parse(&t));
            match doc {
                Err(e) => out.errors.push(format!("{}: {e}", file.display())),
                Ok(doc) => {
                    for (group, methods) in doc {
                        if !seen.insert(group.clone()) {
                            continue;
                        }
                        for (name, mr) in methods {
                            out.rules.insert(format!("{group}.{name}"), mr);
                        }
                    }
                }
            }
        }
        out
    }

    fn signature(&self) -> Option<String> {
        let mut sig = String::new();
        for file in self.files().unwrap_or_default() {
            if let Ok(meta) = std::fs::metadata(&file) {
                let modified = meta
                    .modified()
                    .ok()
                    .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                    .map(|d| d.as_nanos())
                    .unwrap_or_default();
                sig.push_str(&format!("{}|{}|{modified}\n", file.display(), meta.len()));
            }
        }
        Some(sig)
    }
}
