//! 由接口声明、结构体信息和规则生成文档,逻辑与 Go 版 `build.go` / `mask.go` 一致。

use std::any::TypeId;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::Arc;

use sha1::{Digest, Sha1};

use crate::doc::{Endpoint, FieldCheck, Options, Registered, Snapshot, Wrapper};
use crate::filter::compile_mask;
use crate::op::{GroupInfo, Op, Params};
use crate::rules::{lookup, valid_status, FieldRule, MethodRules, Rules};
use crate::schema::{Field, Shape, StructShape, TypeInfo};
use crate::{model_type, param_type, status};
use crate::{Controller, Method, Model, Parameter, Response, ValidateAttribute};

const DEFAULT: &str = "default";

struct MethodCtx<'a> {
    key: &'a str,
    rules: &'a MethodRules,
    key_count: HashMap<String, u32>,
    param_types: Vec<String>,
    /// 生成返回时:外层包装里业务数据字段名,以及替换进去的业务类型。
    wrap: Option<(&'a str, Option<TypeInfo>)>,
    body_prefix: String,
    checks: Vec<FieldCheck>,
    out_paths: Vec<String>,
    map_paths: HashSet<String>,
}

pub(crate) fn build(
    opts: &Options,
    ops: &[Arc<Registered>],
    groups: &HashMap<String, GroupInfo>,
    rules: &Rules,
) -> Snapshot {
    let empty = MethodRules::default();
    let mut controllers: BTreeMap<(i32, String), Controller> = BTreeMap::new();
    let mut counts: HashMap<String, u32> = HashMap::new();
    let mut endpoints = BTreeMap::new();
    for reg in ops {
        let op = &reg.op;
        let info = groups.get(&op.group).cloned().unwrap_or_else(|| GroupInfo {
            name: op.group.clone(),
            ..GroupInfo::default()
        });
        let rule_key = format!("{}.{}", op.group, op.name);
        let n = counts.entry(rule_key.clone()).or_default();
        *n += 1;
        let key = if *n > 1 {
            format!("{rule_key}#{n}")
        } else {
            rule_key.clone()
        };
        let mr = rules.get(&rule_key).unwrap_or(&empty);
        let (method, mc_checks, out, maps) = build_method(opts, &info, reg, &key, mr);

        let has_rules = mr.response.as_ref().is_some_and(|r| !r.is_empty());
        let has_resp = op.resp.is_some() || wrapper(opts, op).is_some();
        // 与 Java 一致:只有返回字段路径真正命中过规则的接口才过滤,规则和返回类型对不上时原样输出
        let response_mask = (has_rules && has_resp && rules_hit(opts, op, mr)).then(|| {
            let mut out = out;
            // 返回类型不是结构体(如 map)又没有外层包装:没有字段可遍历,直接按规则里放行的路径
            if unstructured(opts, op) {
                out.extend(included_paths(mr));
            }
            Arc::new(compile_mask(&out, &maps))
        });
        endpoints.insert(
            (reg.method.clone(), reg.path.clone()),
            Endpoint {
                key: rule_key,
                response_mask,
                checks: mc_checks,
            },
        );
        // 隐藏的接口、分组不进文档,但过滤和校验照常
        if op.hidden || info.hidden {
            continue;
        }
        controllers
            .entry((info.position, info.name.clone()))
            .or_insert_with(|| new_controller(&info))
            .method_list
            .push(method);
    }
    let doc = Response {
        api_info: opts.info.clone(),
        api_list: controllers.into_values().collect(),
        doc_enum_list: Vec::new(),
        global_api_list: Vec::new(),
        groups: vec![DEFAULT.into()],
        versions: vec![DEFAULT.into()],
    };
    Snapshot::new(doc, endpoints)
}

type Built = (Method, Vec<FieldCheck>, Vec<String>, HashSet<String>);

fn build_method(
    opts: &Options,
    info: &GroupInfo,
    reg: &Registered,
    key: &str,
    mr: &MethodRules,
) -> Built {
    let op = &reg.op;
    let full = doc_path(&reg.path);
    let mut api_path = vec![full.clone()];
    let mut paths = Vec::new();
    if !info.path.is_empty() {
        let base = doc_path(&info.path);
        if let Some(rest) = full.strip_prefix(&base) {
            if rest.is_empty() || rest.starts_with('/') {
                api_path = vec![base.clone()];
                if !rest.is_empty() {
                    paths = vec![rest.to_string()];
                }
            }
        }
    }
    let title = if op.summary.is_empty() {
        op.name.clone()
    } else {
        op.summary.clone()
    };
    // 有效状态:规则里的覆盖 > 代码里的声明 > DEFAULT
    let state = match mr.status.as_deref() {
        Some(s) if valid_status(s) => s,
        _ if op.status != status::DEFAULT => op.status,
        _ => status::DEFAULT,
    };
    let mut mc = MethodCtx {
        key,
        rules: mr,
        key_count: HashMap::new(),
        param_types: Vec::new(),
        wrap: None,
        body_prefix: format!("{}.", op.body_name),
        checks: Vec::new(),
        out_paths: Vec::new(),
        map_paths: HashSet::new(),
    };
    let (request, param_names) = build_request(op, &mut mc);
    let response = build_response(opts, op, &mut mc);
    let mut param_types = unique(mc.param_types.clone());
    if param_types.is_empty() {
        param_types = vec![param_type::DEFAULT.into()];
    }
    let method = Method {
        api_path,
        class_name: info.name.clone(),
        description: op.description.clone(),
        global_header_hints: Vec::new(),
        group: vec![DEFAULT.into()],
        hidden: false,
        key: key.to_string(),
        method_headers: opts.method_headers.clone(),
        methods: vec![reg.method.clone()],
        name: op.name.clone(),
        param_names,
        param_type: param_type::DEFAULT.into(),
        param_types,
        paths,
        request,
        response,
        search: unique(vec![op.description.clone(), title.clone()]),
        simple_name: simple_name(&info.name),
        status: state.to_string(),
        status_note: mr.status_note.clone().unwrap_or_default(),
        tags: op.tags.clone(),
        value: title,
        version: vec![DEFAULT.into()],
    };
    // 返回里没声明类型时,业务数据整个放行
    if let (Some(w), None) = (wrapper(opts, op), op.resp) {
        mc.out_paths.push(w.data_field.clone());
    }
    (method, mc.checks, mc.out_paths, mc.map_paths)
}

fn wrapper<'a>(opts: &'a Options, op: &Op) -> Option<&'a Wrapper> {
    opts.wrapper.as_ref().filter(|_| !op.no_wrap)
}

// ---------- 请求 ----------

fn build_request(op: &Op, mc: &mut MethodCtx) -> (Vec<Model>, Vec<String>) {
    let mut models = Vec::new();
    let mut names = Vec::new();
    for group in &op.params {
        let params: Vec<(&'static str, Single)> = match group {
            Params::Fields(location, ty) => match ty.shape() {
                Shape::Struct(s) => flat_fields(&s)
                    .into_iter()
                    .filter(|f| !f.skip_deserialize && !f.hidden)
                    .map(|f| (*location, Single::from(&f)))
                    .collect(),
                _ => Vec::new(),
            },
            Params::One {
                location,
                name,
                description,
                ty,
            } => vec![(*location, Single::new(name, description, *ty))],
        };
        for (location, single) in params {
            let (name, long_type) = (single.name.clone(), single.long_type.clone());
            if let Some(p) = basic_param(location, single, mc) {
                models.push(Model {
                    description: None,
                    group: Vec::new(),
                    method_param_name: Some(name.clone()),
                    model_type: model_type::BASE_DATA.into(),
                    name: long_type,
                    parameters: vec![p],
                    value: None,
                    version: Vec::new(),
                });
                names.push(name);
            }
        }
    }
    if let Some(body) = op.body {
        let mut shape = body.shape();
        let mut kind = model_type::OBJECT;
        if let Shape::List(elem) = shape {
            kind = model_type::ARRAY;
            shape = elem.shape();
        }
        let mut model = object_model(&shape, kind);
        if let Shape::Struct(s) = &shape {
            let prefix = mc.body_prefix.clone();
            model.parameters = struct_params(s, &prefix, true, mc, &mut vec![s.id]);
        }
        models.push(model);
        names.push(op.body_name.clone());
    }
    (models, names)
}

struct Single {
    name: String,
    value: String,
    description: String,
    example: String,
    default_value: String,
    data_type: String,
    long_type: String,
    required: bool,
    position: i32,
}

impl Single {
    fn new(name: &str, description: &str, ty: TypeInfo) -> Self {
        let data_type = ty.shape().data_type();
        Single {
            name: name.to_string(),
            value: description.to_string(),
            description: description.to_string(),
            example: String::new(),
            default_value: String::new(),
            long_type: data_type.clone(),
            data_type,
            required: false,
            position: 0,
        }
    }

    fn from(f: &Field) -> Self {
        Single {
            name: f.request_name.to_string(),
            value: f.value.to_string(),
            description: f.description.to_string(),
            example: f.example.to_string(),
            default_value: f.default_value.to_string(),
            data_type: data_type_of(f, f.ty),
            long_type: f.long_type.to_string(),
            required: f.required,
            position: f.position,
        }
    }
}

/// 路径、查询、请求头这类单值参数。规则路径为 `<名>.<名>`,与 Java 一致;
/// 请求规则里查不到时回退纯 `<名>`(早期版本写出的规则文件用这种写法)。
fn basic_param(location: &str, s: Single, mc: &mut MethodCtx) -> Option<Parameter> {
    let key_name = format!("{}.{}", s.name, s.name);
    let rule = lookup(&mc.rules.request, &key_name).or_else(|| lookup(&mc.rules.request, &s.name));
    let mut p = Parameter {
        children: None,
        data_type: s.data_type,
        decimals: 0,
        default_value: s.default_value,
        description: s.description,
        example: s.example,
        extend_descr: None,
        group: vec![DEFAULT.into()],
        hidden: false,
        key: String::new(),
        key_name: key_name.clone(),
        length: 0,
        long_data_type: Some(s.long_type),
        model_type: None,
        name: s.name,
        param_type: location.to_string(),
        position: s.position,
        required: s.required || location == param_type::PATH,
        validate: None,
        value: s.value,
        version: vec![DEFAULT.into()],
    };
    apply_request_rule(&mut p, rule);
    add_check(mc, &p, &key_name, Vec::new(), rule, true);
    if rule.and_then(|r| r.hidden) == Some(true) {
        return None; // 文档里隐藏,校验照常
    }
    p.key = mc.param_key("req", &key_name);
    mc.param_types.push(p.param_type.clone());
    Some(p)
}

fn typed(data_type: &str) -> bool {
    matches!(
        data_type,
        "Integer" | "Long" | "Double" | "Float" | "Boolean"
    )
}

/// `body_path` 为空表示单值参数。对象、列表字段(`check_type == false`)只做必填和规则校验。
fn add_check(
    mc: &mut MethodCtx,
    p: &Parameter,
    key_name: &str,
    mut body_path: Vec<String>,
    rule: Option<&FieldRule>,
    check_type: bool,
) {
    let rules = rule.and_then(|r| r.validate.clone()).unwrap_or_default();
    let data_type = if check_type && typed(&p.data_type) {
        p.data_type.clone()
    } else {
        String::new()
    };
    if !p.required && rules.is_empty() && data_type.is_empty() {
        return;
    }
    if p.param_type != param_type::BODY {
        body_path = Vec::new();
    } else if body_path.is_empty() {
        body_path = vec![p.name.clone()];
    }
    let remark = if p.value.is_empty() {
        &p.name
    } else {
        &p.value
    };
    mc.checks.push(FieldCheck {
        location: p.param_type.clone(),
        name: p.name.clone(),
        path: body_path,
        field: key_name.to_string(),
        field_name: p.name.clone(),
        remark: remark.clone(),
        required: p.required,
        data_type,
        rules,
    });
}

fn apply_request_rule(p: &mut Parameter, rule: Option<&FieldRule>) {
    let Some(rule) = rule else { return };
    if let Some(d) = rule.description.as_ref().filter(|s| !s.is_empty()) {
        p.description = d.clone();
    }
    if let Some(r) = rule.required {
        p.required = r;
    }
    // DEFAULT 表示"未指定",不覆盖推断出的位置
    if let Some(pt) = &rule.param_type {
        let pt = pt.to_ascii_uppercase();
        if !pt.is_empty() && pt != param_type::DEFAULT {
            p.param_type = pt;
        }
    }
    if let Some(e) = rule.example.as_ref().filter(|s| !s.is_empty()) {
        p.example = e.clone();
    }
    if let Some(v) = rule.validate.as_ref().filter(|v| !v.is_empty()) {
        p.validate = Some(
            v.iter()
                .map(|v| ValidateAttribute {
                    code: v.code.clone(),
                    descr: v.descr.clone(),
                    level: v.level,
                    message: v.message.clone(),
                    pattern: v.pattern.clone(),
                    kind: v.kind.clone(),
                })
                .collect(),
        );
    }
}

// ---------- 返回 ----------

fn build_response<'a>(opts: &'a Options, op: &'a Op, mc: &mut MethodCtx<'a>) -> Vec<Model> {
    let Some(w) = wrapper(opts, op) else {
        let Some(resp) = op.resp else {
            return Vec::new();
        };
        let mut shape = resp.shape();
        let mut kind = model_type::OBJECT;
        if let Shape::List(elem) = shape {
            kind = model_type::ARRAY;
            shape = elem.shape();
        }
        let mut model = object_model(&shape, kind);
        if shape.is_base() {
            model.model_type = model_type::BASE_DATA.into();
            model.description = None;
            model.value = None;
        } else if let Shape::Struct(s) = &shape {
            model.parameters = struct_params(s, "", false, mc, &mut vec![s.id]);
        }
        return vec![model];
    };
    let shape = w.ty.shape();
    let mut model = object_model(&shape, model_type::T_OBJECT);
    if !w.title.is_empty() {
        model.value = Some(w.title.clone());
    }
    if !w.description.is_empty() {
        model.description = Some(w.description.clone());
    }
    if let Shape::Struct(s) = &shape {
        mc.wrap = Some((&w.data_field, op.resp));
        model.parameters = struct_params(s, "", false, mc, &mut vec![s.id]);
        mc.wrap = None;
    }
    vec![model]
}

// ---------- 字段遍历 ----------

/// 展开 `#[serde(flatten)]`。
fn flat_fields(s: &StructShape) -> Vec<Field> {
    fn walk(s: &StructShape, seen: &mut Vec<TypeId>, out: &mut Vec<Field>) {
        for f in (s.fields)() {
            match f.ty.shape() {
                Shape::Struct(inner) if f.flatten => {
                    if !seen.contains(&inner.id) {
                        seen.push(inner.id);
                        walk(&inner, seen, out);
                        seen.pop();
                    }
                }
                _ => out.push(f),
            }
        }
    }
    let mut out = Vec::new();
    walk(s, &mut vec![s.id], &mut out);
    out
}

fn data_type_of(f: &Field, ty: TypeInfo) -> String {
    f.data_type
        .map(str::to_string)
        .unwrap_or_else(|| ty.shape().data_type())
}

fn struct_params(
    s: &StructShape,
    prefix: &str,
    request: bool,
    mc: &mut MethodCtx,
    stack: &mut Vec<TypeId>,
) -> Vec<Parameter> {
    flat_fields(s)
        .iter()
        .filter_map(|f| field(f, prefix, request, mc, stack))
        .collect()
}

/// 生成一个字段的文档节点,`None` 表示该字段既不在文档里、也不输出。
///
/// 接口配置了任意返回规则后,返回字段只保留 `include: true`、`force` 的,以及有下级被保留的上级字段;
/// 请求规则同理(规则里出现即保留)。没有规则的接口保留全部字段。
fn field(
    f: &Field,
    prefix: &str,
    request: bool,
    mc: &mut MethodCtx,
    stack: &mut Vec<TypeId>,
) -> Option<Parameter> {
    let skipped = if request {
        f.skip_deserialize
    } else {
        f.skip_serialize
    };
    if skipped || f.hidden {
        return None;
    }
    let name = if request { f.request_name } else { f.name };
    let mut ty = f.ty;
    // 统一外层包装的数据字段换成业务返回类型
    if let Some((data_field, resp)) = mc.wrap {
        if !request && prefix.is_empty() && name == data_field {
            ty = resp?;
        }
    }
    let key_name = format!("{prefix}{name}");
    let mr = mc.rules;
    let rules = if request { &mr.request } else { &mr.response };
    let rule = lookup(rules, &key_name);
    let mut selected = rules.as_ref().is_none_or(|r| r.is_empty()) || f.force;
    if !selected {
        selected = match rule {
            Some(r) => request || r.include == Some(true),
            None => false,
        };
    }

    let shape = ty.shape();
    let mut p = Parameter {
        children: None,
        data_type: data_type_of(f, ty),
        decimals: 0,
        default_value: f.default_value.into(),
        description: f.description.into(),
        example: f.example.into(),
        extend_descr: Some(Vec::new()),
        group: vec![DEFAULT.into()],
        hidden: false,
        key: String::new(),
        key_name: key_name.clone(),
        length: 0,
        long_data_type: None,
        model_type: Some(shape.model_type().into()),
        name: name.into(),
        param_type: if request {
            param_type::BODY
        } else {
            param_type::QUERY // Java @ApiModelProperty.paramType 的默认值
        }
        .into(),
        position: f.position,
        required: f.required,
        validate: None,
        value: f.value.into(),
        version: vec![DEFAULT.into()],
    };
    let is_base = shape.is_base();
    let is_map = matches!(shape, Shape::Map(..));
    if let Some((elem, is_list)) = shape.child() {
        if !stack.contains(&elem.id) {
            let kind = if is_list {
                model_type::ARRAY
            } else {
                model_type::OBJECT
            };
            let id = elem.id;
            let mut child = object_model(&Shape::Struct(elem), kind);
            stack.push(id);
            if let Some((elem, _)) = ty.shape().child() {
                child.parameters =
                    struct_params(&elem, &format!("{key_name}."), request, mc, stack);
            }
            stack.pop();
            if selected || !child.parameters.is_empty() {
                p.children = Some(Box::new(child));
            }
        }
    }
    if !selected && p.children.is_none() {
        return None;
    }
    if !request {
        if selected {
            mc.out_paths.push(key_name.clone());
        }
        if p.children.is_some() && is_map {
            mc.map_paths.insert(key_name.clone());
        }
    }

    if request {
        apply_request_rule(&mut p, rule);
        mc.param_types.push(p.param_type.clone());
        if selected {
            let body_path = match key_name.strip_prefix(&mc.body_prefix) {
                Some(rest) => rest.split('.').map(str::to_string).collect(),
                None => Vec::new(),
            };
            add_check(mc, &p, &key_name, body_path, rule, is_base);
        }
    } else if let Some(r) = rule {
        if let Some(d) = r.description.as_ref().filter(|s| !s.is_empty()) {
            p.description = d.clone();
        }
        if let Some(req) = r.required {
            p.required = req;
        }
        if let Some(e) = r.example.as_ref().filter(|s| !s.is_empty()) {
            p.example = e.clone();
        }
    }
    let doc_hidden = !f.force && rule.and_then(|r| r.hidden) == Some(true);
    p.key = mc.param_key(if request { "req" } else { "resp" }, &key_name);
    // 规则 hidden:只在文档里隐藏(连同下级),不影响输出和校验
    (!doc_hidden).then_some(p)
}

/// 返回类型里没有可遍历的字段。
fn unstructured(opts: &Options, op: &Op) -> bool {
    wrapper(opts, op).is_none() && op.resp.is_some_and(|r| r.shape().child().is_none())
}

fn included_paths(mr: &MethodRules) -> impl Iterator<Item = String> + '_ {
    mr.response
        .iter()
        .flatten()
        .filter(|(_, r)| r.as_ref().is_some_and(|r| r.include == Some(true)))
        .map(|(path, _)| path.clone())
}

/// 返回字段规则有没有命中返回类型(沿放行的字段向下)。返回类型不是结构体时无从判断,按命中处理。
fn rules_hit(opts: &Options, op: &Op, mr: &MethodRules) -> bool {
    let w = wrapper(opts, op);
    let root = match (w, op.resp) {
        (Some(w), _) => w.ty.shape().child(),
        (None, Some(resp)) => resp.shape().child(),
        _ => None,
    };
    let Some((root, _)) = root else { return true };

    struct Walk<'a> {
        op: &'a Op,
        data_field: Option<&'a str>,
        mr: &'a MethodRules,
    }
    impl Walk<'_> {
        fn walk(&self, s: &StructShape, prefix: &str, stack: &mut Vec<TypeId>, top: bool) -> bool {
            let mut hit = false;
            for f in flat_fields(s) {
                if f.skip_serialize || f.hidden {
                    continue;
                }
                let path = format!("{prefix}{}", f.name);
                let rule = lookup(&self.mr.response, &path);
                hit |= rule.is_some();
                let mut ty = f.ty;
                if top && self.data_field == Some(f.name) {
                    match self.op.resp {
                        Some(resp) => ty = resp,
                        None => continue,
                    }
                }
                if !(f.force || rule.is_some_and(|r| r.include == Some(true))) {
                    continue;
                }
                if let Some((elem, _)) = ty.shape().child() {
                    if !stack.contains(&elem.id) {
                        stack.push(elem.id);
                        hit |= self.walk(&elem, &format!("{path}."), stack, false);
                        stack.pop();
                    }
                }
            }
            hit
        }
    }
    let walk = Walk {
        op,
        data_field: w.map(|w| w.data_field.as_str()),
        mr,
    };
    walk.walk(&root, "", &mut vec![root.id], true)
}

impl MethodCtx<'_> {
    /// 与 Go 版相同的算法,同一接口两种实现算出的 key 一致。
    fn param_key(&mut self, side: &str, key_name: &str) -> String {
        let k = format!("{side}|{key_name}");
        let n = self.key_count.entry(k.clone()).or_default();
        *n += 1;
        let ordinal = char::from_u32('0' as u32 + *n).unwrap_or('?');
        let hash = Sha1::digest(format!("{}|{k}|{ordinal}", self.key));
        hash[..12].iter().map(|b| format!("{b:02x}")).collect()
    }
}

fn object_model(shape: &Shape, kind: &str) -> Model {
    let title = match shape {
        Shape::Struct(s) => s.title.map(str::to_string),
        _ => None,
    };
    Model {
        description: Some(String::new()),
        group: vec![DEFAULT.into()],
        method_param_name: None,
        model_type: kind.into(),
        name: shape.full_name(),
        parameters: Vec::new(),
        value: Some(title.unwrap_or_else(|| shape.data_type())),
        version: vec![DEFAULT.into()],
    }
}

fn new_controller(info: &GroupInfo) -> Controller {
    let simple = simple_name(&info.name);
    let title = if info.title.is_empty() {
        simple.clone()
    } else {
        info.title.clone()
    };
    Controller {
        description: info.description.clone(),
        group: vec![DEFAULT.into()],
        hidden: false,
        hidden_method: Vec::new(),
        method_list: Vec::new(),
        name: info.name.clone(),
        path: (!info.path.is_empty()).then(|| vec![info.path.clone()]),
        position: info.position,
        protocols: "HTTP".into(),
        search: unique(vec![info.description.clone(), title.clone()]),
        show_method: Vec::new(),
        simple_name: simple,
        status: status::DEFAULT.into(),
        tags: info.tags.clone(),
        value: title,
        version: vec![DEFAULT.into()],
    }
}

/// `com.example.UserController` -> `UserController`,`app::user` -> `user`
fn simple_name(full: &str) -> String {
    match full.rsplit(['.', '/', ':']).next() {
        Some(s) if !s.is_empty() => s.to_string(),
        _ => full.to_string(),
    }
}

/// axum 的通配 `{*path}` 在文档里写成 `{path}`。
fn doc_path(path: &str) -> String {
    path.replace("{*", "{")
}

fn unique(items: Vec<String>) -> Vec<String> {
    let mut seen = HashSet::new();
    items
        .into_iter()
        .filter(|s| seen.insert(s.clone()))
        .collect()
}
