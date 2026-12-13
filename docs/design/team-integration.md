# 与团队版对接:服务注册与 MCP 审计落库

状态:契约冻结(2026-11-18,主会话制定;2026-11-19 团队版改为免费开源并入本仓库)。Java、Go 两边以本文为准,改动先找主会话。

团队版(免费开源,同在本仓库 `csap-apidoc-team/` 目录,独立部署)把多个服务的文档集中到"文档中心",并在同一界面查 MCP 调用审计。开源版需要提供两样东西:

1. **服务注册客户端**(Java、Go 都做):服务启动后把自己的地址报给团队版,团队版据此拉取 `/csap/apidoc`。
2. **MCP 审计写入数据库**(只有 Java,Go 没有 MCP):在数据库模式的库里多一张 `{prefix}mcp_audit` 表。

两项都**默认关闭**,不配置时行为与 1.4.0 完全相同;不依赖团队版的任何代码。

## 1. 服务注册协议

### 1.1 请求

```
POST {url}/api/open/v1/services/register
Authorization: Bearer {token}
Content-Type: application/json

{
  "service": "order-service",
  "instanceId": "10.0.0.5:8080",
  "baseUrl": "http://10.0.0.5:8080",
  "docPath": "/csap/apidoc",
  "language": "java",
  "frameworkVersion": "1.5.0"
}
```

| 字段 | 必填 | 说明 |
|---|---|---|
| `service` | 是 | 与数据库模式的 `service` 相同含义;**两边默认值规则一致**,见 1.3 |
| `instanceId` | 是 | 同一服务内唯一;默认 `host:port`(Go 默认取 `baseUrl` 的 host:port) |
| `baseUrl` | 是 | 团队版能访问到的服务地址,不带末尾 `/`,包含 context-path |
| `docPath` | 否 | 文档接口路径,默认 `/csap/apidoc` |
| `language` | 是 | `java` / `go`(以后的语言用小写名) |
| `frameworkVersion` | 是 | csap-apidoc 版本,Java 取构建时写入的版本,Go 取模块常量 |

响应 `200 {"heartbeatSeconds": 30}`。客户端按返回值周期性**重复发送同一个请求**作为心跳。取值规则(两边一致):`heartbeatSeconds` 是正整数时取值并限制到 10–300(小于 10 取 10,大于 300 取 300);缺失、不是数字、不是整数、小于等于 0 时用 30。

### 1.2 注销

服务正常关闭时发送一次(超时 2 秒,失败忽略)。条件:至少注册成功过一次,**或首次注册请求还在途**(请求可能已到达团队版;2026-11-19 补充,两边一致):

```
POST {url}/api/open/v1/services/deregister
Authorization: Bearer {token}
{"service": "order-service", "instanceId": "10.0.0.5:8080"}
```

### 1.3 客户端行为(两边必须一致)

- **绝不影响业务**:注册在后台线程 / goroutine 进行;团队版不可达、返回错误都不能阻止启动或抛到业务代码。
- 超时:连接 + 读取共 3 秒。
- 失败重试:按心跳周期继续发;连续失败时日志降噪(首次失败 warn,之后每 10 次 warn 一次,恢复时 info 一次)。
- `401` / `403`:warn 一次"令牌无效或权限不足",之后按 300 秒周期重试。
- **日志、异常信息里不得出现令牌**。
- `service` 默认值:Java 依次取 `csap.apidoc.team.service` → `csap.apidoc.database.service` → `spring.application.name` → `default`;Go 依次取 `TeamOptions.Service` → 数据库模式的 `Service` → `default`。
- `baseUrl`:Java 可不填,自动推断为 `http://{本机首个非回环 IPv4}:{server.port}{server.servlet.context-path}`,推断不出时 warn 并不注册;Go **必填**(Go 无法可靠得知监听地址),为空时不注册并 warn 一次。
- 未开启(`enabled=false` 或 `url` 为空)时不创建线程、不发请求。

### 1.4 配置

Java(`csap.apidoc.team.*`,新模块 `csap-apidoc-team-client`,由 `csap-apidoc-boot-starter` 引入,Spring Boot 2 / 3 都支持,Java 11 字节码):

```yaml
csap:
  apidoc:
    team:
      enabled: false
      url: ""              # 团队版地址,例如 http://team.example.com:8090
      token: ""            # 团队版控制台创建的 REGISTER 令牌,建议用环境变量
      service: ""
      base-url: ""
      instance-id: ""
      doc-path: /csap/apidoc
```

Go(新包 `github.com/csap-ai/csap-apidoc/csap-apidoc-go/team`):

```go
reg := team.Register(ctx, team.Options{
    URL: "http://team.example.com:8090", Token: os.Getenv("CSAP_TEAM_TOKEN"),
    Service: "order-service", BaseURL: "http://10.0.0.5:8080",
    // InstanceID、DocPath、HTTPClient、Logger(slog)可选
})
defer reg.Close() // 发送注销并停止心跳
```

### 1.5 测试要求

- 用本地 HTTP 测试服务器校验:请求路径、方法、header、body 字段;心跳间隔取自响应;注销;401 降频;团队版不可达时启动不受影响;日志中无令牌。
- Java 与 Go 对同一组配置发出的请求体字段一致(主会话验收时比对)。

## 2. MCP 审计写入数据库(Java)

### 2.1 开关

```yaml
csap:
  apidoc:
    mcp:
      audit:
        store: memory      # memory(默认,1.3.0 行为) / sqlite(等同 persist: true) / database
```

- `store: database` 时使用数据库模式(`csap-apidoc-database`)的 DataSource、方言和表前缀;未启用数据库模式时启动 warn 并退回 `memory`。
- 原有 `persist: true` 继续有效,等同 `store: sqlite`(兼容)。
- 内存环形缓冲照旧保留(DevTools 的 MCP 审计页仍从内存读)。写库为异步、有界队列(满了丢弃并计数 warn),不阻塞 MCP 请求。

### 2.2 表 `{prefix}mcp_audit`

| 列 | 类型 | 说明 |
|---|---|---|
| `id` | 自增 BIGINT 主键 | |
| `service` | VARCHAR(128) | 同数据库模式 `service` |
| `at` | BIGINT | 毫秒 |
| `caller` | VARCHAR(128) | 调用方(令牌名) |
| `remote_address` | VARCHAR(64) | |
| `tool` | VARCHAR(128) | |
| `target` | VARCHAR(512) | 目标接口 |
| `arguments` | TEXT/CLOB | 已脱敏、已截断的参数摘要 |
| `status` | INT | |
| `success` | SMALLINT | 0/1 |
| `result` | TEXT/CLOB | 已脱敏、已截断的结果摘要 |
| `duration_ms` | BIGINT | |

- 索引:`(service, at)`、`(at)`。
- 六种方言(MySQL、PostgreSQL、达梦、人大金仓、SQLite、H2)各一份建表脚本,风格与 `{prefix}rule` 相同(不写 `DEFAULT ''`,程序显式写值);`create-tables: false` 或只读模式下不建表,表不存在时 warn 并退回 `memory`。
- 保留:`csap.apidoc.mcp.audit.max-rows`(默认 10000)对 database 同样生效,按 `service` 定期删除超出的旧记录(每 10 分钟一次)。
- 写入内容与内存审计相同,脱敏规则(`mask-fields`)先于写库生效。

### 2.3 测试要求

H2 + Testcontainers(MySQL、PostgreSQL)各验证建表、写入、清理;未开数据库模式时的退回;队列满时不阻塞。

## 3. API 监控上报(1.6.0,Java、Go)

把每个接口的调用次数、错误数和耗时分布按分钟汇总后报给团队版。**默认关闭**;关闭时不装任何过滤器 / 中间件、不起线程,开销为零。只统计次数和耗时,**不采集参数、请求头、请求体、返回内容、实际请求路径、调用方身份**。服务端存储与页面见团队版契约 `csap-apidoc-team/docs/design/team-1.6.md` 第 4 节。

### 3.1 指标

按 `(method, path)` 统计,`path` 是**路由模板**而不是实际路径(`/orders/{id}`,不是 `/orders/42`):

| 字段 | 说明 |
|---|---|
| `count` | 完成的请求数 |
| `s4xx` / `s5xx` | 状态码 400–499 / 500–599 的请求数;抛到框架外的异常、panic 记 500 |
| `sumMicros` / `maxMicros` | 耗时合计、最大值(微秒) |
| `hist` | 耗时直方图,稀疏数组 `[[桶号, 次数], ...]`,按桶号升序,次数之和等于 `count` |

耗时 = 采集点进入到返回(异步请求到完成)的服务端时间,不含网络传输。

路由模板的写法(两边一致):参数统一写成 `{name}`(gin `:id`、`*path` → `{id}`、`{path}`;fiber / echo 的无名通配 `*` → `{*}`),Java 取 Spring MVC 匹配到的模式(不含 context-path),Go 取框架匹配到的路由(含分组前缀)。以下请求**不统计**:没匹配到任何路由(404 扫描)、静态资源(模式 `/**`)、框架自带的 `/csap/**`、`/devtools*`、`/csap-api.html`、`/csap-ui/**`、`/favicon.ico`、Spring 的 `/error`。

单个实例、单个分钟窗口内最多 500 个不同接口,超出的合并记在 `method="*"`、`path="(other)"`。

### 3.2 直方图分桶

对数线性分桶,每个 2 的幂区间再均分 64 份,桶宽不超过下界的 1/64,取桶中点时相对误差 ≤ 0.79%。`v` 是微秒耗时(负数按 0,超过 `2^32-1` 按 `2^32-1`):

```
v < 64     桶号 = v
否则        e = floor(log2(v)); shift = e - 6; 桶号 = shift * 64 + (v >> shift)

桶号 < 128  下界 = 桶号,宽 = 1
否则        shift = 桶号 / 64 - 1(整除); 下界 = (桶号 - shift*64) << shift; 宽 = 1 << shift
```

桶号范围 0–1727。直方图可直接相加,所以跨实例、跨时间合并不损失精度。分位数:`rank = ceil(q * count)`,从小到大累加到 `rank` 所在的桶,取 `下界 + (宽 - 1) / 2`。

黄金值(Java、Go 单元测试都要对上):

| v | 0 | 63 | 64 | 127 | 128 | 129 | 1000 | 1000000 | 4294967295 |
|---|---|---|---|---|---|---|---|---|---|
| 桶号 | 0 | 63 | 64 | 127 | 128 | 128 | 317 | 954 | 1727 |

### 3.3 聚合周期

按服务端时钟的整分钟(UTC 毫秒对齐到 60000)开窗。请求记入它**完成时**所在的分钟。一个分钟结束后该窗口封口,不再变化;上报线程在每分钟第 2–10 秒(进程启动时随机定一个偏移)发送已封口的窗口。正常关闭时把当前未满的窗口一并发出(总超时 2 秒)。

### 3.4 请求

```
POST {url}/api/open/v1/metrics
Authorization: Bearer {token}          # 与注册相同的 REGISTER 令牌
Content-Type: application/json

{
  "service": "order-service",
  "instanceId": "10.0.0.5:8080",
  "bootId": "9f2c4a1b7d3e",            // 进程启动时随机生成,8–32 位 [a-z0-9]
  "dropped": 0,                         // 上次成功上报以来因缓冲溢出丢掉的请求数
  "windows": [
    {"minute": 1797000000000,
     "endpoints": [
       {"method": "GET", "path": "/orders/{id}", "count": 3, "s4xx": 0, "s5xx": 1,
        "sumMicros": 40100, "maxMicros": 20100, "hist": [[526, 2], [590, 1]]}
     ]}
  ]
}
```

- `service`、`instanceId` 与注册请求取值相同;环境由令牌决定(同注册)。
- 一次最多 10 个窗口、合计最多 2000 条接口记录,超出分多次发。
- 响应 `200 {"accepted": n, "rejected": m}`(条数)。`rejected` 是团队版不收的记录(超出时间范围、字段非法),客户端不重发。
- **幂等**:同一 `(service, instanceId, bootId, minute, method, path)` 重复上报是覆盖,不累加,所以超时后重发不会重复计数。
- 团队版只收 `now - 2 小时` 到 `now + 5 分钟` 之间的窗口。

### 3.5 失败处理(两边一致)

- 不影响业务:记录只在内存里加计数;发送在单独的后台线程 / goroutine。连接 + 读取超时 3 秒。
- **有界缓冲**:待发送最多 60 个窗口且合计不超过 5000 条接口记录;超出丢**最旧**的,丢掉的请求数累加到 `dropped`。内存上限与流量无关。
- 按响应处理:

| 结果 | 处理 |
|---|---|
| 2xx | 移出缓冲 |
| 网络错误、超时、408、429、5xx | 保留,下一分钟重发 |
| 409(服务还没注册)| 保留,下一分钟重发 |
| 401 / 403 | 保留,300 秒后重试,只 warn 一次 |
| 404(团队版低于 1.6)| 丢弃本批,600 秒内不再发,只 warn 一次 |
| 其它 4xx | 丢弃本批(重发也不会成功),warn |

- 日志降噪同注册:连续失败首次 warn,之后每 10 次一次,恢复时 info;日志和异常里不出现令牌。

### 3.6 配置

监控依附于注册:只有注册开启且 `url`、`token` 配好时才能开。

```yaml
csap:
  apidoc:
    team:
      enabled: true
      url: http://team.example.com:8090
      token: ${CSAP_TEAM_TOKEN}
      metrics:
        enabled: true      # 默认 false
```

```go
reg := team.Register(ctx, team.Options{..., Metrics: true}) // 默认 false
defer reg.Close()                                           // 先补发监控数据,再注销
r.Use(ginadapter.Metrics(reg.Metrics()))                    // chi / echo / fiber 同名;net/http 用 nethttpadapter.Metrics(reg.Metrics(), mux)
```

中间件放在最外层(第一个 `Use`),耗时和状态码才包含其它中间件;gin 要放在 `gin.Recovery()` **之前**。`reg.Metrics()` 未开启时返回 nil,适配器拿到 nil 时直接放行。

### 3.7 版本兼容

- 注册请求(第 1 节)不变,1.5 客户端对 1.6 团队版照常工作。
- 1.6 客户端对旧团队版:监控上报得到 404,按 3.5 静默停发,注册不受影响。
- 以后加字段只追加;团队版忽略不认识的字段。分桶方式若要改,换新的请求路径,不在原路径上改含义。

## 4. 版本

开源 Java 1.5.0、Go v0.3.0 提供第 1、2 节能力,与团队版 1.0 同期发布;第 3 节随 1.6.0 发布(日期以路线图为准)。
