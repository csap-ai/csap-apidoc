//! 运行时文档:登记接口、加载规则、生成快照。请求读的是整体替换的快照。

use std::collections::{BTreeMap, HashMap};
use std::sync::{Arc, Mutex, OnceLock};

use http::HeaderMap;

use crate::builder::build;
use crate::filter::Node;
use crate::op::{GroupInfo, Op};
use crate::rules::{merge, RuleSource, Rules, ValidateRule};
use crate::schema::{ApiType, TypeInfo};
use crate::{ApiInfo, MethodHeader, Response};

/// 统一外层包装,如 `{code,message,data}`。注册一次,所有接口的返回都套在里面,规则路径以 `data.` 开头。
pub struct Wrapper {
    pub(crate) ty: TypeInfo,
    pub(crate) data_field: String,
    pub(crate) title: String,
    pub(crate) description: String,
}

impl Wrapper {
    /// 如 `Wrapper::new::<ApiResult<()>>()`;业务数据字段的类型会换成接口的返回类型。
    pub fn new<T: ApiType>() -> Self {
        Wrapper {
            ty: TypeInfo::of::<T>(),
            data_field: "data".into(),
            title: String::new(),
            description: String::new(),
        }
    }

    pub fn data_field(mut self, name: impl Into<String>) -> Self {
        self.data_field = name.into();
        self
    }

    pub fn title(mut self, s: impl Into<String>) -> Self {
        self.title = s.into();
        self
    }

    pub fn description(mut self, s: impl Into<String>) -> Self {
        self.description = s.into();
        self
    }
}

type AuthFn = Box<dyn Fn(&HeaderMap) -> bool + Send + Sync>;

pub(crate) struct Options {
    pub(crate) info: ApiInfo,
    pub(crate) sources: Vec<Box<dyn RuleSource>>,
    pub(crate) wrapper: Option<Wrapper>,
    pub(crate) method_headers: Vec<MethodHeader>,
    pub(crate) auth: Option<AuthFn>,
}

pub struct DocBuilder(Options);

impl DocBuilder {
    pub fn info(mut self, info: ApiInfo) -> Self {
        self.0.info = info;
        self
    }

    /// 字段规则来源,可以多次调用,后面的覆盖前面的。
    pub fn rules(mut self, source: impl RuleSource) -> Self {
        self.0.sources.push(Box::new(source));
        self
    }

    pub fn wrapper(mut self, wrapper: Wrapper) -> Self {
        self.0.wrapper = Some(wrapper);
        self
    }

    /// 每个接口默认的请求头,默认只有 Content-Type(与 Java 一致)。
    pub fn method_headers(mut self, headers: Vec<MethodHeader>) -> Self {
        self.0.method_headers = headers;
        self
    }

    /// 文档接口的鉴权,返回 false 时回 401。默认不鉴权(与 Java 一致)。
    pub fn doc_auth(mut self, f: impl Fn(&HeaderMap) -> bool + Send + Sync + 'static) -> Self {
        self.0.auth = Some(Box::new(f));
        self
    }

    pub fn build(self) -> Doc {
        Doc(Arc::new(Inner {
            opts: self.0,
            state: Mutex::new(State::default()),
        }))
    }
}

pub(crate) struct Registered {
    pub(crate) method: String,
    pub(crate) path: String,
    pub(crate) op: Op,
}

#[derive(Default)]
struct State {
    ops: Vec<Arc<Registered>>,
    groups: HashMap<String, GroupInfo>,
    rules: Rules,
    signature: Vec<Option<String>>,
    loaded: bool,
    snapshot: Option<Arc<Snapshot>>,
}

struct Inner {
    opts: Options,
    state: Mutex<State>,
}

/// 运行时文档。可以廉价克隆,各份共享同一份数据。
#[derive(Clone)]
pub struct Doc(Arc<Inner>);

/// 某一时刻的完整文档。
pub struct Snapshot {
    pub doc: Response,
    pub(crate) endpoints: HashMap<String, HashMap<String, Arc<Endpoint>>>,
    data: OnceLock<String>,
}

/// 一条接口的运行时信息,过滤、校验中间件按方法和路由模板查找。
pub struct Endpoint {
    /// 规则的键 `分组.接口`。
    pub key: String,
    /// 返回字段过滤掩码,`None` 表示不过滤。
    pub response_mask: Option<Arc<Node>>,
    /// 请求参数校验项。
    pub checks: Vec<FieldCheck>,
}

/// 一个请求字段的校验项。
#[derive(Clone, Default, Debug)]
pub struct FieldCheck {
    /// 取值位置,见 [`crate::param_type`]。
    pub location: String,
    /// 非 BODY 时的参数名。
    pub name: String,
    /// BODY 时在 JSON 里的路径,经过数组时对每个元素校验。
    pub path: Vec<String>,
    /// 规则路径,如 `request.items.name`。
    pub field: String,
    pub field_name: String,
    /// 字段说明,错误信息用。
    pub remark: String,
    pub required: bool,
    /// 单值参数的类型名(Integer、Long…),非空时校验格式。
    pub data_type: String,
    pub rules: Vec<ValidateRule>,
}

impl Snapshot {
    pub(crate) fn new(doc: Response, endpoints: BTreeMap<(String, String), Endpoint>) -> Self {
        let mut map: HashMap<String, HashMap<String, Arc<Endpoint>>> = HashMap::new();
        for ((method, path), ep) in endpoints {
            map.entry(path).or_default().insert(method, Arc::new(ep));
        }
        Snapshot {
            doc,
            endpoints: map,
            data: OnceLock::new(),
        }
    }

    /// 按方法和路由模板(axum 的 `MatchedPath`)查找接口。没单独声明 HEAD 时按 GET 处理。
    pub fn endpoint(&self, method: &str, path: &str) -> Option<Arc<Endpoint>> {
        let methods = self.endpoints.get(path)?;
        methods
            .get(method)
            .or_else(|| methods.get("GET").filter(|_| method == "HEAD"))
            .cloned()
    }

    pub(crate) fn data(&self) -> &str {
        self.data
            .get_or_init(|| crate::json::marshal_csap(&self.doc, 1, "$.data"))
    }
}

impl Doc {
    pub fn builder() -> DocBuilder {
        DocBuilder(Options {
            info: ApiInfo::default(),
            sources: Vec::new(),
            wrapper: None,
            method_headers: vec![MethodHeader {
                description: "上下文类型".into(),
                example: "Content-Type=application/json".into(),
                hidden: false,
                key: "Content-Type".into(),
                position: 0,
                required: true,
                value: "application/json".into(),
            }],
            auth: None,
        })
    }

    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.0.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn group(&self, group: GroupInfo) {
        let mut s = self.state();
        s.groups.insert(group.name.clone(), group);
        s.snapshot = None;
    }

    /// 登记一条接口。`path` 用 axum 的写法(`/users/{id}`),要写完整路径。
    pub fn register(&self, method: &str, path: &str, op: Op) {
        let mut s = self.state();
        s.ops.push(Arc::new(Registered {
            method: method.to_ascii_uppercase(),
            path: path.to_string(),
            op,
        }));
        s.snapshot = None;
    }

    /// 文档接口是否放行这次请求。
    pub fn authorized(&self, headers: &HeaderMap) -> bool {
        self.0.opts.auth.as_ref().is_none_or(|f| f(headers))
    }

    fn signatures(&self) -> Vec<Option<String>> {
        self.0.opts.sources.iter().map(|s| s.signature()).collect()
    }

    fn reload(&self, state: &mut State) -> Result<(), String> {
        // 先取签名再读内容,两者之间的修改会在下次检查时再加载
        let signature = self.signatures();
        let mut all = Vec::new();
        let mut errors = Vec::new();
        for source in &self.0.opts.sources {
            let loaded = source.load();
            all.push(loaded.rules);
            errors.extend(loaded.errors);
        }
        // 出错时:第一次加载用成功的那部分;之后保留上一次的规则,避免规则突然丢失
        if errors.is_empty() || !state.loaded {
            state.rules = merge(all);
        }
        state.signature = signature;
        state.loaded = true;
        state.snapshot = None;
        if errors.is_empty() {
            Ok(())
        } else {
            let msg = errors.join("; ");
            tracing::warn!("apidoc: load rules: {msg}");
            Err(msg)
        }
    }

    /// 重新加载规则,对应 Java 的 `flush=true`。
    pub fn refresh(&self) -> Result<(), String> {
        self.reload(&mut self.state())
    }

    /// 规则内容变了就重新加载,返回是否加载过。
    pub fn reload_if_changed(&self) -> bool {
        let signature = self.signatures();
        let mut s = self.state();
        if s.loaded && s.signature == signature {
            return false;
        }
        let _ = self.reload(&mut s);
        true
    }

    pub fn snapshot(&self) -> Arc<Snapshot> {
        let mut s = self.state();
        if !s.loaded {
            let _ = self.reload(&mut s);
        }
        if let Some(snap) = &s.snapshot {
            return snap.clone();
        }
        let snap = Arc::new(build(&self.0.opts, &s.ops, &s.groups, &s.rules));
        s.snapshot = Some(snap.clone());
        snap
    }
}
