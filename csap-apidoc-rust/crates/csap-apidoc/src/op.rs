use crate::schema::{ApiType, TypeInfo};
use crate::{param_type, status};

/// 分组信息,对应 Java 的 Controller(`@Api`)。
#[derive(Clone, Default)]
pub struct GroupInfo {
    /// 规则文件的一级键,如 `example.UserController`。
    pub name: String,
    /// 显示名,空时取 `name` 的最后一段。
    pub title: String,
    pub description: String,
    pub position: i32,
    /// 公共路径前缀,用于拆分 `apiPath` / `paths`。
    pub path: String,
    pub tags: Vec<String>,
    pub hidden: bool,
}

pub(crate) enum Params {
    /// 结构体的每个字段是一个单值参数。
    Fields(&'static str, TypeInfo),
    /// 单个参数。
    One {
        location: &'static str,
        name: String,
        description: String,
        ty: TypeInfo,
    },
}

/// 一条接口声明,对应 Java 的 `@ApiOperation` 加方法签名。参数写法与 axum 的提取器对应:
///
/// ```ignore
/// Op::new("example.UserController", "get")
///     .summary("查询用户")
///     .path_param::<i64>("id", "用户ID")   // Path<i64>
///     .query::<ListQuery>()                // Query<ListQuery>
///     .body::<CreateUser>()                // Json<CreateUser>
///     .resp::<User>()                      // 业务返回类型,不含统一外层包装
/// ```
pub struct Op {
    pub(crate) group: String,
    pub(crate) name: String,
    pub(crate) summary: String,
    pub(crate) description: String,
    pub(crate) params: Vec<Params>,
    pub(crate) body: Option<TypeInfo>,
    pub(crate) body_name: String,
    pub(crate) resp: Option<TypeInfo>,
    pub(crate) no_wrap: bool,
    pub(crate) hidden: bool,
    pub(crate) tags: Vec<String>,
    pub(crate) status: &'static str,
}

impl Op {
    /// `group`、`name` 是规则文件的一级、二级键。
    pub fn new(group: impl Into<String>, name: impl Into<String>) -> Self {
        Op {
            group: group.into(),
            name: name.into(),
            summary: String::new(),
            description: String::new(),
            params: Vec::new(),
            body: None,
            body_name: "request".into(),
            resp: None,
            no_wrap: false,
            hidden: false,
            tags: Vec::new(),
            status: status::DEFAULT,
        }
    }

    pub fn summary(mut self, s: impl Into<String>) -> Self {
        self.summary = s.into();
        self
    }

    pub fn description(mut self, s: impl Into<String>) -> Self {
        self.description = s.into();
        self
    }

    /// 路径参数结构体(`Path<T>`,字段名与路由里的 `{名}` 一致)。
    pub fn path<T: ApiType>(mut self) -> Self {
        self.params
            .push(Params::Fields(param_type::PATH, TypeInfo::of::<T>()));
        self
    }

    pub fn query<T: ApiType>(mut self) -> Self {
        self.params
            .push(Params::Fields(param_type::QUERY, TypeInfo::of::<T>()));
        self
    }

    /// 请求头结构体,字段用 `#[serde(rename = "X-...")]` 写头名。
    pub fn header<T: ApiType>(mut self) -> Self {
        self.params
            .push(Params::Fields(param_type::HEADER, TypeInfo::of::<T>()));
        self
    }

    /// 表单(`application/x-www-form-urlencoded`)结构体。
    pub fn form<T: ApiType>(mut self) -> Self {
        self.params
            .push(Params::Fields(param_type::FORM, TypeInfo::of::<T>()));
        self
    }

    /// 单个路径参数(`Path<i64>` 这类写法)。
    pub fn path_param<T: ApiType>(
        mut self,
        name: impl Into<String>,
        description: impl Into<String>,
    ) -> Self {
        self.params.push(Params::One {
            location: param_type::PATH,
            name: name.into(),
            description: description.into(),
            ty: TypeInfo::of::<T>(),
        });
        self
    }

    /// JSON 请求体。参数名默认 `request`,即规则路径的第一段。
    pub fn body<T: ApiType>(mut self) -> Self {
        self.body = Some(TypeInfo::of::<T>());
        self
    }

    pub fn body_name(mut self, name: impl Into<String>) -> Self {
        self.body_name = name.into();
        self
    }

    /// 业务返回类型,不含统一外层包装。
    pub fn resp<T: ApiType>(mut self) -> Self {
        self.resp = Some(TypeInfo::of::<T>());
        self
    }

    /// 该接口的返回不套统一外层包装。
    pub fn no_wrap(mut self) -> Self {
        self.no_wrap = true;
        self
    }

    /// 不出现在文档里。
    pub fn hidden(mut self) -> Self {
        self.hidden = true;
        self
    }

    pub fn tags<I: IntoIterator<Item = S>, S: Into<String>>(mut self, tags: I) -> Self {
        self.tags = tags.into_iter().map(Into::into).collect();
        self
    }

    pub fn deprecated(mut self) -> Self {
        self.status = status::DEPRECATED;
        self
    }

    pub fn finished(mut self) -> Self {
        self.status = status::FINISH;
        self
    }
}
