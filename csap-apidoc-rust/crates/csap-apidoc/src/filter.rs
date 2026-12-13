//! 返回字段过滤:按路径白名单裁剪 JSON,保持原有的键顺序和格式(与 Go 版 `filter.ModePath` 一致)。

use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::Arc;

use crate::rules::{to_camel, to_underline};

/// 编译好的字段掩码。子掩码为 `None` 表示该键的值原样保留;对数组,掩码作用于每个元素。
#[derive(Default, Debug)]
pub struct Node {
    fields: HashMap<String, Option<Arc<Node>>>,
    /// 不为 `None` 时对象被当成 map:所有键都保留,每个值套用这个掩码。
    map_values: Option<Arc<Node>>,
}

#[derive(Debug, PartialEq, Eq)]
pub enum PruneError {
    Syntax,
    /// 嵌套超过 256 层。
    TooDeep,
}

impl std::fmt::Display for PruneError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            PruneError::Syntax => "invalid JSON",
            PruneError::TooDeep => "JSON nested too deeply",
        })
    }
}

impl std::error::Error for PruneError {}

const MAX_DEPTH: usize = 256;

#[derive(Default)]
struct Draft {
    fields: BTreeMap<String, usize>,
    map_values: Option<usize>,
}

/// 由放行的字段路径(点号分隔)生成掩码。`map_paths` 里的路径值是 map。
pub fn compile_mask(include: &[String], map_paths: &HashSet<String>) -> Node {
    let mut arena = vec![Draft::default()];
    for path in include.iter().filter(|p| !p.is_empty()) {
        let mut n = 0;
        let segs: Vec<&str> = path.split('.').collect();
        for (i, seg) in segs.iter().enumerate() {
            n = child(&mut arena, n, seg);
            let is_map = map_paths.contains(&segs[..=i].join("."));
            if is_map && arena[n].map_values.is_none() {
                arena.push(Draft::default());
                arena[n].map_values = Some(arena.len() - 1);
            }
            if i + 1 < segs.len() {
                if let Some(values) = arena[n].map_values {
                    n = values; // 下一段在 map 值里继续
                }
            }
        }
    }
    // 根节点始终是白名单(即使为空也不能变成"原样输出")
    let mut memo = HashMap::new();
    Node {
        fields: arena[0]
            .fields
            .iter()
            .map(|(k, &c)| (k.clone(), finalize(&arena, c, &mut memo)))
            .collect(),
        map_values: None,
    }
}

/// 返回(必要时创建)键为 `seg` 的子节点,下划线、驼峰两种写法指向同一个节点。
fn child(arena: &mut Vec<Draft>, parent: usize, seg: &str) -> usize {
    if let Some(&c) = arena[parent].fields.get(seg) {
        return c;
    }
    let aliases = [seg.to_string(), to_underline(seg), to_camel(seg)];
    let existing = aliases
        .iter()
        .find_map(|k| arena[parent].fields.get(k).copied());
    let c = existing.unwrap_or_else(|| {
        arena.push(Draft::default());
        arena.len() - 1
    });
    for k in aliases {
        arena[parent].fields.insert(k, c);
    }
    c
}

/// 没有下级的节点变成 `None`(整个值原样保留)。
fn finalize(
    arena: &[Draft],
    n: usize,
    memo: &mut HashMap<usize, Option<Arc<Node>>>,
) -> Option<Arc<Node>> {
    if let Some(done) = memo.get(&n) {
        return done.clone();
    }
    let draft = &arena[n];
    let node = if let Some(values) = draft.map_values {
        finalize(arena, values, memo).map(|v| {
            Arc::new(Node {
                fields: HashMap::new(),
                map_values: Some(v),
            })
        })
    } else if draft.fields.is_empty() {
        None
    } else {
        Some(Arc::new(Node {
            fields: draft
                .fields
                .iter()
                .map(|(k, &c)| (k.clone(), finalize(arena, c, memo)))
                .collect(),
            map_values: None,
        }))
    };
    memo.insert(n, node.clone());
    node
}

impl Node {
    /// 键是否输出,以及值要用的子掩码。
    fn allow(&self, key: &str) -> Option<Option<&Node>> {
        match &self.map_values {
            Some(v) => Some(Some(v)),
            None => self.fields.get(key).map(|c| c.as_deref()),
        }
    }
}

/// 按掩码裁剪 JSON。`src` 不是合法 JSON 时返回错误。
pub fn prune(src: &[u8], mask: &Node) -> Result<Vec<u8>, PruneError> {
    let mut p = Pruner {
        src,
        out: Vec::with_capacity(src.len()),
    };
    let start = p.ws(0);
    p.out.extend_from_slice(&src[..start]);
    let end = p.value(start, Some(mask), 0)?;
    p.out.extend_from_slice(&src[end..]); // 末尾空白原样保留
    if p.ws(end) != src.len() {
        return Err(PruneError::Syntax);
    }
    Ok(p.out)
}

struct Pruner<'a> {
    src: &'a [u8],
    out: Vec<u8>,
}

impl Pruner<'_> {
    fn ws(&self, mut i: usize) -> usize {
        while matches!(self.src.get(i), Some(b' ' | b'\t' | b'\n' | b'\r')) {
            i += 1;
        }
        i
    }

    fn at(&self, i: usize) -> Result<u8, PruneError> {
        self.src.get(i).copied().ok_or(PruneError::Syntax)
    }

    /// 处理从 `i` 开始的一个值,返回值结束的位置。
    fn value(&mut self, i: usize, mask: Option<&Node>, depth: usize) -> Result<usize, PruneError> {
        if depth > MAX_DEPTH {
            return Err(PruneError::TooDeep);
        }
        match (self.at(i)?, mask) {
            (b'{', Some(m)) => self.object(i, m, depth),
            (b'[', Some(m)) => self.array(i, m, depth),
            _ => {
                let end = skip(self.src, i)?;
                self.out.extend_from_slice(&self.src[i..end]);
                Ok(end)
            }
        }
    }

    fn object(&mut self, i: usize, mask: &Node, depth: usize) -> Result<usize, PruneError> {
        let src = self.src;
        self.out.push(b'{');
        let lead_start = i + 1;
        let mut i = self.ws(lead_start);
        let lead = &src[lead_start..i]; // 第一个成员前的空白,逗号后随成员一起写
        if self.at(i)? == b'}' {
            self.out.extend_from_slice(lead);
            self.out.push(b'}');
            return Ok(i + 1);
        }
        let mut wrote = false;
        loop {
            if self.at(i)? != b'"' {
                return Err(PruneError::Syntax);
            }
            let key_start = i;
            let key_end = skip_string(src, i)?;
            let key: String =
                serde_json::from_slice(&src[key_start..key_end]).map_err(|_| PruneError::Syntax)?;
            let colon = self.ws(key_end);
            if self.at(colon)? != b':' {
                return Err(PruneError::Syntax);
            }
            let value_start = self.ws(colon + 1);
            let value_end = match mask.allow(&key) {
                Some(child) => {
                    if wrote {
                        self.out.push(b',');
                    }
                    self.out.extend_from_slice(lead);
                    self.out.extend_from_slice(&src[key_start..value_start]);
                    wrote = true;
                    self.value(value_start, child, depth + 1)?
                }
                None => skip(src, value_start)?,
            };
            let k = self.ws(value_end);
            match self.at(k)? {
                b',' => i = self.ws(k + 1),
                b'}' => {
                    if wrote {
                        self.out.extend_from_slice(&src[value_end..k]);
                    }
                    self.out.push(b'}');
                    return Ok(k + 1);
                }
                _ => return Err(PruneError::Syntax),
            }
        }
    }

    fn array(&mut self, i: usize, mask: &Node, depth: usize) -> Result<usize, PruneError> {
        let src = self.src;
        self.out.push(b'[');
        let mut i = i + 1;
        loop {
            let j = self.ws(i);
            self.out.extend_from_slice(&src[i..j]);
            i = j;
            if self.at(i)? == b']' {
                self.out.push(b']');
                return Ok(i + 1);
            }
            let end = self.value(i, Some(mask), depth + 1)?;
            let k = self.ws(end);
            self.out.extend_from_slice(&src[end..k]);
            match self.at(k)? {
                b',' => {
                    self.out.push(b',');
                    i = k + 1;
                }
                b']' => {
                    self.out.push(b']');
                    return Ok(k + 1);
                }
                _ => return Err(PruneError::Syntax),
            }
        }
    }
}

/// 从 `i` 开始的值结束的位置,不做输出。
fn skip(src: &[u8], mut i: usize) -> Result<usize, PruneError> {
    match src.get(i).ok_or(PruneError::Syntax)? {
        b'"' => skip_string(src, i),
        b'{' | b'[' => {
            let mut depth = 0usize;
            while let Some(&c) = src.get(i) {
                match c {
                    b'"' => {
                        i = skip_string(src, i)?;
                        continue;
                    }
                    b'{' | b'[' => depth += 1,
                    b'}' | b']' => {
                        depth -= 1;
                        if depth == 0 {
                            return Ok(i + 1);
                        }
                    }
                    _ => {}
                }
                i += 1;
            }
            Err(PruneError::Syntax)
        }
        _ => {
            let len = src[i..]
                .iter()
                .position(|c| matches!(c, b',' | b'}' | b']' | b' ' | b'\t' | b'\n' | b'\r'))
                .unwrap_or(src.len() - i);
            if len == 0 {
                return Err(PruneError::Syntax);
            }
            Ok(i + len)
        }
    }
}

fn skip_string(src: &[u8], i: usize) -> Result<usize, PruneError> {
    let mut j = i + 1;
    while let Some(&c) = src.get(j) {
        match c {
            b'\\' => j += 2,
            b'"' => return Ok(j + 1),
            _ => j += 1,
        }
    }
    Err(PruneError::Syntax)
}
