//! 示例应用本体,`csap-apidoc-axum` 的测试也直接用它。

use std::time::{SystemTime, UNIX_EPOCH};

use axum::extract::{Path, Query};
use axum::{Json, Router};
use csap_apidoc::{ApiInfo, ApiType, Doc, GroupInfo, Mode, Op, Validator, Wrapper, YamlDir};
use csap_apidoc_axum::{ApiRouter, FilterLayer, ValidateLayer};
use serde::{Deserialize, Serialize};

/// 统一外层包装,对应 Java 的 ApiResult。
#[derive(Serialize, ApiType)]
struct ApiResult<T> {
    #[api(doc = "返回编码", example = "0", force)]
    code: String,
    #[api(doc = "返回的描述", example = "成功", force)]
    message: String,
    #[api(doc = "返回的数据", force)]
    data: Option<T>,
    #[api(doc = "服务端时间戳(毫秒)", force)]
    time: i64,
}

fn ok<T>(data: T) -> Json<ApiResult<T>> {
    let time = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or_default();
    Json(ApiResult {
        code: "0".into(),
        message: "成功".into(),
        data: Some(data),
        time,
    })
}

#[derive(Serialize, ApiType)]
struct Page<T> {
    #[api(doc = "总数")]
    total: i64,
    #[api(doc = "数据")]
    rows: Vec<T>,
}

#[derive(Serialize, Deserialize, ApiType)]
struct Address {
    #[api(doc = "城市", example = "上海")]
    city: String,
    #[api(doc = "街道")]
    street: String,
}

#[derive(Serialize, ApiType)]
#[serde(rename_all = "camelCase")]
struct User {
    #[api(doc = "用户ID", example = "1001")]
    id: i64,
    #[api(doc = "姓名", desc = "用户的真实姓名", example = "张三")]
    name: String,
    #[api(doc = "年龄")]
    age: i32,
    #[api(doc = "手机号")]
    phone: String,
    #[api(doc = "标签")]
    tags: Vec<String>,
    #[api(doc = "地址")]
    address: Option<Address>,
    #[api(doc = "创建时间", data_type = "Date")]
    created_at: String,
}

#[derive(Deserialize, ApiType)]
struct ListQuery {
    #[api(doc = "关键字", desc = "按姓名模糊匹配")]
    keyword: Option<String>,
    #[api(doc = "页码", default = "1")]
    page: Option<i32>,
    #[api(doc = "每页条数", default = "20")]
    size: Option<i32>,
}

#[derive(Deserialize, ApiType)]
struct CreateUserReq {
    #[api(doc = "姓名", required)]
    name: String,
    #[api(doc = "年龄")]
    age: Option<i32>,
    #[api(doc = "手机号")]
    phone: Option<String>,
    #[api(doc = "地址")]
    address: Option<Address>,
}

fn user(id: i64, name: &str) -> User {
    User {
        id,
        name: name.into(),
        age: 30,
        phone: "13800000000".into(),
        tags: vec![],
        address: None,
        created_at: "2026-12-13T00:00:00Z".into(),
    }
}

async fn list(Query(q): Query<ListQuery>) -> Json<ApiResult<Page<User>>> {
    let name = q.keyword.unwrap_or_else(|| "张三".into());
    let size = q.size.unwrap_or(20).max(1);
    let total = i64::from(q.page.unwrap_or(1) <= 1 && size > 0);
    ok(Page {
        total,
        rows: vec![user(1001, &name)],
    })
}

async fn get_user(Path(id): Path<i64>) -> Json<ApiResult<User>> {
    ok(user(id, "张三"))
}

async fn create(Json(req): Json<CreateUserReq>) -> Json<ApiResult<User>> {
    let mut u = user(1002, &req.name);
    u.age = req.age.unwrap_or(0);
    u.phone = req.phone.unwrap_or_default();
    u.address = req.address;
    ok(u)
}

/// `rules_dir` 是 YAML 规则目录(与 Java method-field.yaml 同格式)。
pub fn build(rules_dir: &str) -> (Doc, Router) {
    let doc = Doc::builder()
        .info(ApiInfo {
            title: "示例接口".into(),
            description: "csap-apidoc axum 示例".into(),
            ..ApiInfo::default()
        })
        .rules(YamlDir::new(rules_dir))
        .wrapper(
            Wrapper::new::<ApiResult<()>>()
                .title("公用参数")
                .description("公用参数说明"),
        )
        .build();
    doc.group(GroupInfo {
        name: "example.UserController".into(),
        title: "用户管理".into(),
        description: "用户的增删改查".into(),
        path: "/api/v1/users".into(),
        ..GroupInfo::default()
    });
    let op = |name: &str| Op::new("example.UserController", name);
    let app = ApiRouter::new(doc.clone())
        .get(
            "/api/v1/users",
            op("list")
                .summary("用户列表")
                .query::<ListQuery>()
                .resp::<Page<User>>(),
            list,
        )
        .get(
            "/api/v1/users/{id}",
            op("get")
                .summary("查询用户")
                .path_param::<i64>("id", "用户ID")
                .resp::<User>(),
            get_user,
        )
        .post(
            "/api/v1/users",
            op("create")
                .summary("新增用户")
                .body::<CreateUserReq>()
                .resp::<User>(),
            create,
        )
        .into_router()
        .layer(ValidateLayer::new(
            Validator::new(doc.clone()).mode(Mode::Enforce),
        ))
        .layer(FilterLayer::new(doc.clone()));

    (doc, app)
}
