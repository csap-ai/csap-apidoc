# csap-apidoc-go

CSAP Apidoc 的 Go 实现,协议为 Apache-2.0。与 Java 版(1.1.x、1.2.0)协议兼容,返回过滤和校验的行为对齐 Java 1.2.0。

- **运行时生成接口文档**:启动时从路由、结构体和字段规则生成文档,规则改了不用重启。文档页面与 Java 版是同一份。
- **控制文档里显示哪些字段**:每个接口的请求参数和返回字段都可以单独设成显示或隐藏。
- **控制实际返回哪些字段**:返回字段按白名单过滤,代码里返回了、但规则没放行的字段不会输出。
- **请求参数校验**:必填、正则、长度、范围等,关闭 / 观察 / 拦截三种模式。
- **后台管理**:内嵌 Java 版 DevTools 页面,在线修改字段规则,实时生效,保留修改记录,可以回滚,多实例自动同步。
- **导出**:OpenAPI 3.1 和 Postman。

> 状态:**可用,v0.1.1**。gin、echo、chi、fiber 与标准库 net/http 适配;YAML / SQL 规则来源;后台管理。更新见 [CHANGELOG.md](CHANGELOG.md),设计见 [docs/DESIGN.md](docs/DESIGN.md)。完整的接入文档在官网 Go 版页面(仓库 `website/docs/go/index.md`)。

## 安装

```bash
go get github.com/csap-ai/csap-apidoc/csap-apidoc-go@v0.1.1
```

最低 Go 1.22。根包只依赖标准库;SQL 规则来源不引入数据库驱动,由使用方自己 import。

### 其他框架的适配器

echo、chi、fiber 适配器(1.6.0 起)各是独立的 Go 模块,用哪个装哪个,不用的框架不会进你的依赖:

```bash
go get github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/echo@v1.6.0   # 或 adapter/chi、adapter/fiber
```

## 用法(gin)

```go
import (
    apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
    ginadapter "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/gin"
    "github.com/csap-ai/csap-apidoc/csap-apidoc-go/devtools"
    "github.com/csap-ai/csap-apidoc/csap-apidoc-go/strategy"
    "github.com/csap-ai/csap-apidoc/csap-apidoc-go/strategy/yaml"
    "github.com/csap-ai/csap-apidoc/csap-apidoc-go/validate"
)

type GetUserReq struct {
    ID int64 `uri:"id" doc:"用户ID"`
}

type User struct {
    ID   int64  `json:"id" doc:"用户ID" doc_example:"1001"`
    Name string `json:"name" doc:"姓名" doc_desc:"用户的真实姓名"`
}

doc := apidoc.New(apidoc.Options{
    Wrapper: &apidoc.Wrapper{Type: Result{}}, // 统一外层包装 {code,message,data},可选
    // 字段规则:与 Java method-field.yaml 同格式;多实例部署可换成 strategy/sql
    Strategies: []strategy.Strategy{yaml.Dir("csap-api-doc/method-field")},
})
go doc.Watch(ctx) // 规则文件 / 数据库改了自动重新加载,不用重启
doc.Group(apidoc.GroupInfo{Name: "example.UserController", Title: "用户管理", Path: "/api/v1/users"})

r := gin.New()
r.Use(
    ginadapter.ResponseFilter(doc), // 按规则只输出白名单字段
    ginadapter.RequestValidator(validate.New(doc, validate.Options{
        Mode: validate.Observe, // Off(默认) / Observe(只记录) / Enforce(拦截)
    })),
)
g := ginadapter.Mount(r, doc) // 挂 /csap/apidoc*、/csap/openapi.json、/csap/openapi/postman、/csap-api.html
g.GET("/api/v1/users/:id",
    apidoc.Op("example.UserController", "get").Summary("查询用户").Req(GetUserReq{}).Resp(User{}),
    getUser)

// 后台管理 /devtools-ui:默认不开启,必须配置鉴权
ginadapter.MountDevtools(r, devtools.MustNew(doc, devtools.Options{
    Auth:  devtools.BasicAuth("admin", os.Getenv("DEVTOOLS_PASSWORD")),
    Realm: "csap-apidoc devtools",
}))
```

### 隐藏接口和分组

`apidoc.Op(...).Hidden()` 隐藏一个接口,`apidoc.GroupInfo{Hidden: true}` 隐藏整个分组。**隐藏只影响文档**:文档 JSON、文档页、OpenAPI / Postman / JSON Schema 导出、Mock、DevTools 列表里都没有它,但返回字段过滤和请求校验照常生效。

- 隐藏接口的规则仍从 YAML / 数据库等规则源读取;Go 版 DevTools 列不出它,要改规则请改规则源,或先取消隐藏。这一点与 Java 版不同:Java 版 DevTools 能列出并编辑隐藏接口。
- 从旧版本升级时注意:以前隐藏接口既不过滤也不校验。已经给它配过规则的,升级后会生效。

## 用法(标准库 net/http)

```go
// doc、v(validate.New)、dt(devtools.New)的创建方式同上面的 gin 示例
import nethttpadapter "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/nethttp"

mux := http.NewServeMux()
m := nethttpadapter.Mount(mux, doc)
m.Use(nethttpadapter.ResponseFilter(doc), nethttpadapter.RequestValidator(v)) // 作用于之后注册的路由
m.GET("/api/v1/users/{id}", apidoc.Op("example.UserHandler", "get").Req(GetUserReq{}).Resp(User{}), h.Get)
nethttpadapter.MountDevtools(mux, dt)
```

## 用法(echo / chi / fiber)

`doc`、`v`、`dt` 的创建方式同上。

**echo(v4)**

```go
import echoadapter "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/echo"

e := echo.New()
e.Use(echoadapter.ResponseFilter(doc), echoadapter.RequestValidator(v))
r := echoadapter.Mount(e, doc)
api := r.Group("/api/v1/users")
api.GET("/:id", apidoc.Op("example.UserController", "get").Req(GetUserReq{}).Resp(User{}), getUser)
echoadapter.MountDevtools(e, dt)
```

参数顺序与 echo 一致:业务 handler 在前,路由中间件在后。中间件用 `e.Use` 或路由组的 `Use` 注册,不要用 `e.Pre`。handler 返回 error、由 `HTTPErrorHandler` 写出的错误体不过滤。

**chi(v5)**

```go
import chiadapter "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/chi"

r := chi.NewRouter()
r.Use(chiadapter.ResponseFilter(doc), chiadapter.RequestValidator(v)) // chi 要求在注册路由(含 Mount)之前
m := chiadapter.Mount(r, doc)
m.Route("/api/v1/users", func(api *chiadapter.Router) {
    api.Get("/{id}", apidoc.Op("example.UserController", "get").Req(GetUserReq{}).Resp(User{}), getUser)
})
chiadapter.MountDevtools(r, dt)
```

`Router` 有 `Route/Group/With/Use/Method/Get/Post/Put/Delete/Patch`;已有的子路由用 `m.Wrap(sub, "/挂载路径")` 包装。路径参数的正则约束(`{id:[0-9]+}`)不进文档。

**fiber(v2)**

```go
import fiberadapter "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/fiber"

app := fiber.New()
app.Use(fiberadapter.ResponseFilter(doc))
app.Use(fiberadapter.RequestValidator(v))
r := fiberadapter.Mount(app, doc)
api := r.Group("/api/v1/users")
api.Get("/:id", apidoc.Op("example.UserController", "get").Req(GetUserReq{}).Resp(User{}), getUser)
fiberadapter.MountDevtools(app, dt)
```

中间件可以装在 `app.Use`、路由组或单个路由上。传给 `ShouldFilter`、`OnViolation` 等钩子的 `*http.Request` 是从 fiber 请求转换的副本。`compress` 中间件放在过滤中间件之前(外层);流式响应不过滤;DevTools 的请求体还受 `fiber.Config.BodyLimit`(默认 4MB)限制。fiber v3 需要 Go 1.25 以上,本适配器用 v2。

## 示例

完整示例:[examples/gin-basic](examples/gin-basic/main.go)、[examples/nethttp-basic](examples/nethttp-basic/main.go)。

```bash
go run ./examples/gin-basic      # http://localhost:8080/csap-api.html、/devtools-ui
go run ./examples/nethttp-basic  # http://localhost:8081/csap-api.html、/devtools-ui
(cd examples/echo-basic && go run .)   # http://localhost:8082
(cd examples/chi-basic && go run .)    # http://localhost:8083
(cd examples/fiber-basic && go run .)  # http://localhost:8084
```

示例的后台默认只允许本机访问;设置 `CSAP_DEVTOOLS_PASSWORD` 后改为 Basic 认证(用户名 admin)。标签说明、请求参数位置的推断规则见 [docs/DESIGN.md](docs/DESIGN.md) 第 3.1.1、3.1.2 节。

## 接口

| 路径 | 说明 |
|---|---|
| `/csap-api.html` | 文档页面(静态资源在 `/csap-ui/` 下,`Options.UIPrefix` 可改) |
| `/csap/apidoc`、`/csap/apidoc/parent`、`/csap/apidoc/method`、`/csap/apidoc/{分组}` | 与 Java 版相同 |
| `/csap/openapi.json` | OpenAPI 3.1 |
| `/csap/openapi/postman` | Postman Collection v2.1,与 Java 输出一致 |
| `/devtools-ui` | 后台管理页面(需 `devtools.New` 并挂载) |
| `/csap/yaml/*`、`/devtools/*` | 后台管理接口,与 Java DevTools 前端兼容 |
| `/csap/yaml/history`、`/csap/yaml/rollback` | 修改记录与回滚(Go 版新增) |

## 注册到团队版(可选)

团队版把多个服务的文档汇聚到文档中心。服务启动后用 `team.Register` 把自己的地址报过去(默认关闭,Go 没有 MCP,只有注册):

```go
reg := team.Register(ctx, team.Options{
    URL: os.Getenv("CSAP_TEAM_URL"), Token: os.Getenv("CSAP_TEAM_TOKEN"),
    Service: "order-service", BaseURL: "http://10.0.0.5:8080", // BaseURL 必填
})
defer reg.Close() // 发送注销并停止心跳
```

接口监控(调用量、错误数、耗时分布,默认关闭)用 `Options.Metrics` 加适配器的 `Metrics` 中间件开启。

详见 [docs/TEAM.md](docs/TEAM.md)。

## 与 Java 版的关系

| Java | Go |
|---|---|
| `@ApiModelProperty` 等注解 | 结构体标签 `doc:"..."` |
| `@DocGlobalHeader`、`@DocAuth` | `Options` / `GroupInfo` / `Operation` 的 `HeaderHint`、`Auth` |
| `method-field.yaml`(YAML 策略) | 同格式,可直接使用 |
| 数据库模式(1.4.0 起) | SQL 策略(SQLite / PostgreSQL / MySQL / 达梦 / 人大金仓),与 Java 共用同一套表,用 `service` 区分,见 [docs/SQL.md](docs/SQL.md) |
| 失败体不过滤(只过滤正常返回的对象) | 默认只裁剪 2xx;业务失败也返回 200 时用 `Options.ShouldFilterBody` / `apidoc.SuccessField`,见 [docs/FILTER-BODY.md](docs/FILTER-BODY.md) |
| 版本管理与破坏性变更检测 | `cmd/csap-apidoc-diff`(单个静态二进制,Java / Go 服务都能比),见 [docs/DIFF.md](docs/DIFF.md) |
| 接口状态、字段库、Mock、JSON Schema(1.4.0 起) | 同一份约定,见 [docs/STATUS.md](docs/STATUS.md)、[docs/FIELD-LIBRARY.md](docs/FIELD-LIBRARY.md)、[docs/MOCK.md](docs/MOCK.md) |
| Redis 模式(1.4.0 起) | `strategy/redis`,键与脚本和 Java 约定一致,见 [docs/REDIS.md](docs/REDIS.md);YAML 导入 SQL / Redis 用 `strategy.Import`,见 [docs/IMPORT.md](docs/IMPORT.md) |
| csap-validation | `validate` 包,默认关闭,另有观察模式 |
| `@Api(hidden)`、`@ApiOperation(hidden)` | `GroupInfo.Hidden`、`Operation.Hidden()`,语义相同:只影响文档,过滤和校验照常,见[隐藏接口和分组](#隐藏接口和分组) |
| DevTools | 接口兼容,页面相同;新增修改记录和回滚 |

## 开发

```bash
go vet ./... && go test -race ./...
for d in adapter/echo adapter/chi adapter/fiber; do (cd $d && go vet ./... && go test -race ./...); done  # 独立模块;公共场景在 internal/adaptertest
(cd integration && go test -race ./...)  # SQL 策略集成测试,默认 SQLite;CSAP_TEST_PG_DSN / CSAP_TEST_MYSQL_DSN / CSAP_TEST_REDIS_ADDR 加测
scripts/sync-ui.sh --ref origin/main     # 从 Java 仓库同步两套前端的构建产物
```

## License

[Apache License 2.0](../LICENSE)
