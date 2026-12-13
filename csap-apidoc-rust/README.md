# csap-apidoc(Rust 版,预览)

CSAP Apidoc 的 Rust 实现,协议为 Apache-2.0。文档协议、YAML 规则文件和校验行为与 Java 版、Go 版一致。

> **状态:预览(1.6.0)**。API 可能调整;crate 名还没定,**尚未发布到 crates.io**。目前只支持 axum 0.8。

## 支持范围

| 能力 | 1.6.0 预览 |
|---|---|
| 文档协议 `/csap/apidoc`、`/parent`、`/method`、`/{分组}` | 支持 |
| `method-field.yaml` 规则(与 Java 同格式),修改后热加载 | 支持(只读) |
| 返回字段过滤(路径白名单) | 支持,axum/tower 中间件 |
| 请求参数校验(关闭 / 观察 / 拦截) | 支持,axum/tower 中间件 |
| 内嵌文档页面、DevTools | 不支持,计划 1.7 |
| 数据库 / SQLite / Redis 规则来源、团队版注册 | 不支持,计划 1.7 |
| actix-web | 不支持,计划 1.7 |
| OpenAPI、Postman、JSON Schema、Mock、字段库 | 不支持 |

没有内嵌页面时,可以用团队版的文档中心,或任何读 `/csap/apidoc` 的工具查看文档。

## 用法

还没发布。用路径依赖;代码合入主分支后也可以用 git 依赖:

```toml
[dependencies]
csap-apidoc = { git = "https://github.com/csap-ai/csap-apidoc" }
csap-apidoc-axum = { git = "https://github.com/csap-ai/csap-apidoc" }
```

Rust 没有运行时反射,结构体用 `#[derive(ApiType)]`,接口在注册路由时用 `Op` 声明一次:

```rust
use csap_apidoc::{ApiType, Doc, Mode, Op, Validator, Wrapper, YamlDir};
use csap_apidoc_axum::{watch, ApiRouter, FilterLayer, ValidateLayer};

#[derive(serde::Serialize, ApiType)]
struct User {
    /// 用户ID
    id: i64,
    #[api(doc = "姓名", desc = "用户的真实姓名", example = "张三")]
    name: String,
}

let doc = Doc::builder()
    .rules(YamlDir::new("csap-api-doc/method-field"))
    .wrapper(Wrapper::new::<ApiResult<()>>())   // 统一外层包装 {code,message,data},可选
    .build();
watch(doc.clone(), std::time::Duration::from_secs(2)); // 规则文件改了自动生效

let app = ApiRouter::new(doc.clone())
    .get(
        "/api/v1/users/{id}",
        Op::new("example.UserController", "get")
            .summary("查询用户")
            .path_param::<i64>("id", "用户ID")   // Path<i64>
            .resp::<User>(),
        get_user,
    )
    .into_router()                              // 同时挂上 /csap/apidoc*
    .layer(ValidateLayer::new(Validator::new(doc.clone()).mode(Mode::Enforce)))
    .layer(FilterLayer::new(doc));
```

`Op` 上与提取器对应的方法:`path::<T>()` / `path_param`、`query::<T>()`、`header::<T>()`、`form::<T>()`、`body::<T>()`(规则路径以 `request.` 开头)、`resp::<T>()`。

字段属性 `#[api(...)]`:`doc`(缺省取 `///` 注释首行)、`desc`、`example`、`default`、`required`、`hidden`(不进文档,有返回规则时也不输出)、`force`(始终输出)、`data_type`、`position`。`serde` 的 `rename`、`rename_all`、`skip*`、`flatten` 会照着处理。

不用 `ApiRouter` 时,可以用 `doc.register(方法, 完整路由, op)` 声明,文档路由用 `doc_routes(&doc)` 挂上。

完整示例:[examples/axum-basic](examples/axum-basic/src/app.rs)

```bash
cargo run -p axum-basic   # http://127.0.0.1:8085/csap/apidoc
```

## 与 Java / Go 版的差异

接入方式:

- 用派生宏和 `Op` 代替注解(Java)和结构体标签(Go);分组名、接口名必须写明,不从函数名推断。
- axum 列不出已注册的路由,**没声明的路由不会出现在文档里**。
- 返回过滤的开关在 `FilterLayer` 上(`disable`、`should_filter`、`should_filter_body` + `success_field`)。

行为:

- 返回过滤只有路径白名单(Go 的 `ModePath`),没有按 Java 类型合并的 `ModeCsap`。
- 规则只从 YAML 读,不写回;字段模板、`mock` 段会被忽略。
- 全局请求头建议、认证建议(`@DocGlobalHeader`、`@DocAuth`)还不支持。
- `u32` 的类型名是 `Long`(Go 的 `uint32` 是 `Integer`),避免合法的大数被类型校验拦下。
- 隐藏的接口、分组不进文档,但**过滤和校验照常**(Go 版隐藏后两者都不做)。
- 校验拦截返回的错误体不会再被返回过滤裁剪。
- 返回类型不是结构体(如 map)且没有外层包装时,按规则里 `include: true` 的键过滤(Go 版目前会裁成 `{}`)。
- `HEAD` 请求按对应的 `GET` 接口校验。
- 返回 JSON 嵌套超过 256 层时回 500,不会不过滤就放行。
- 正则用 Rust `regex`:`\d` `\w` `\s` 与 Java、Go 一样只匹配 ASCII;不支持环视和反向引用(Go 同样不支持),这类规则记错误日志后跳过。

与 Go 版相同、需要注意的限制:

- 请求体超过 1MB(`max_body_bytes`)或是 multipart 时,请求体里的字段不校验。大小限制请另用 axum 的 `DefaultBodyLimit`。
- 过滤只处理 JSON。压缩中间件要装在 `FilterLayer` 外层;handler 自己返回压缩过的内容时无法过滤(记警告日志)。
- 响应不是合法 JSON 时原样输出。

## crate 名(待定)

下面几个名字在 2026-12-13 查询时 crates.io 上都还没人用:

| 方案 | 包含 | 说明 |
|---|---|---|
| `csap-apidoc`(当前用的) | `csap-apidoc`、`csap-apidoc-axum`、`csap-apidoc-derive` | 与仓库、Go 模块同名 |
| `csap-doc` | `csap-doc`、`csap-doc-axum`、`csap-doc-derive` | 更短 |
| `csapdoc` | `csapdoc`、`csapdoc-axum`、`csapdoc-derive` | 不带连字符 |

定名前各 crate 设了 `publish = false`。

## 开发

```bash
cargo fmt --all --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
```

一致性测试:

- 请求校验:`docs/conformance/validation-cases.json`,Java、Go、Rust 共用;
- 文档输出:与 Go 版同一应用的 `/csap/apidoc*` 逐行对比(类型全名除外)。Go 版输出有变化时,在 `crates/csap-apidoc-axum/tests/parity` 下 `go run .` 重新生成基准。
