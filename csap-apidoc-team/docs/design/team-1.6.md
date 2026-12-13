# CSAP Apidoc 团队版 1.6 设计与契约

本文只写 1.6.0 **新增和改变**的部分;没提到的一律沿用 [team-1.0.md](team-1.0.md) 和 [team-1.1.md](team-1.1.md)。

1.6.0 是 Java、Go、团队版第一次统一版本号(团队版从 1.1.0 直接到 1.6.0)。

| 编号 | 内容 | 章节 |
|---|---|---|
| T1 | 破坏性变更告警与发布记录 | 第 1 节 |
| T2–T4 | 细粒度权限、SSO、API 监控 | 各工作线在本文追加 |

通用约定:1.6 的全部表结构改动同属 **schema 版本 3**。后续工作线把自己的建表和改列语句追加到 `server/schema-template.sql` 与 `server/upgrade-3-template.sql`,不要另起版本号。

## 1. 破坏性变更告警与发布记录(T1)

团队版拉到的服务文档发生变化时存快照,和上一份快照对比,形成跨服务的"发布记录";出现破坏性变更时控制台标红并发 Webhook。服务侧(Java / Go)**不需要任何改动**。

### 1.1 什么时候记快照

在文档中心每次成功拉取之后(按环境、按服务):

1. 按 `csap-apidoc-diff` 同样的方式把 `/csap/apidoc` 抽成精简文档(去掉随机 key、时间戳、示例值等)。抽不出来(没有 `apiList`)就跳过,不影响文档中心。
2. 对精简文档的接口和枚举部分(不含标题、版本号)算 SHA-256;与该 (环境, 服务) 最新快照相同则什么都不做。
3. **多实例**:注册服务有多个在线实例(不同地址)时,内容变化后再拉其它实例;只要有一个能拉到且内容不同,就认为正在滚动发布,本轮不记,下一轮再看。拉不到的实例忽略。
4. 写入新快照,同时算出与上一份的差异,存在同一行。第一份快照是基线,不算发布记录。

同一 (环境, 服务) 的记录过程串行执行(团队版单实例部署)。团队版重启后以库里最新快照为基线,不会重复记录。

差异为空(例如只有长度上限放宽)时快照照常更新,但时间线里不显示。

长期灰度(新旧实例一直并存且文档不同)期间不会产生记录,直到各实例一致。

### 1.2 表结构(schema 版本 2 → 3)

| 表 | 列 | 说明 |
|---|---|---|
| `csap_team_doc_snapshot` | `id` 自增 PK, `env_key` VARCHAR(32), `service` VARCHAR(128), `content_hash` VARCHAR(64), `doc_content`(大文本), `doc_version` VARCHAR(128) 可空, `framework_version` VARCHAR(64) 可空, `prev_id` BIGINT 可空, `change_count` INT, `breaking_count` INT, `warning_count` INT, `info_count` INT, `ignored_count` INT, `changes_json`(大文本,可空), `created_at` BIGINT;索引 (`env_key`,`service`,`id`)、(`created_at`) | 一行 = 一份快照 + 它相对上一份的差异。`change_count > 0` 的行就是发布记录 |
| `csap_team_diff_ignore` | `service` VARCHAR(128) PK, `rules_text`(大文本), `updated_by` VARCHAR(128), `updated_at` BIGINT | 按服务配置的忽略清单,不分环境 |

- `doc_content` 是 `csap-apidoc-snapshot/1` 格式的 JSON,可直接交给 `csap-apidoc-diff` 比较。
- `doc_version` 是文档里的应用版本(`apiInfo.version`);`framework_version` 是服务注册时上报的值。
- 大文本类型:MySQL `LONGTEXT`,PostgreSQL / 人大金仓 `TEXT`,达梦 / H2 `CLOB`。
- 五种方言的脚本由 `generate-schema.sh` 生成:新库 `schema/{dialect}.sql`,旧库 `schema/upgrade/3/{dialect}.sql`(模板 `upgrade-3-template.sql`)。达梦、人大金仓**未在真实库验证**。
- 启动时自动升级:1 → 2 → 3 依次执行。`create-tables=false` 时不自动升级,启动失败并提示要手工执行的脚本。
- 每个 (环境, 服务) 保留最近 `csap.team.releases.keep-per-service`(默认 200)份快照,更早的删除。
- 删除服务时同时删除它的快照和忽略清单;只删某个环境的地址时删该环境的快照。

### 1.3 对比规则

用 Java 重写 `csap-apidoc-go/apidiff`,**两边结论必须完全一致**:接口配对与改名、每条差异的 `level`、`kind`、`endpoint`、`where`、`field`、`message`、`old`、`new`,以及排序和忽略清单匹配。级别为 `breaking` / `warning` / `info`,规则表见仓库 `docs/design/1.4.0-api-diff.md`。

黄金用例在 `csap-apidoc-go/apidiff/testdata/golden/`,由 Go 测试生成和校验,Java 测试读同一批文件:

```bash
go test ./apidiff -run Golden -update   # 改了规则后重新生成(在 csap-apidoc-go/ 下)
```

改 Go 的规则后,Go 测试要求重新生成用例,重新生成后 Java 测试会失败,直到 Java 跟着改。

与 Go 的已知差别:文档里字段类型不符合协议(例如字符串字段给了数组)时,Go 直接报错,Java 宽松读取。

### 1.4 忽略规则

写法与 `csap-apidoc-diff` 的忽略清单相同:每行 `接口 [变更类型 [字段]]`,`*` 通配,`#` 注释。按服务配置,最多 20000 字。

- 在**记录时**套用:命中的差异标 `ignored=true`,不计入三个级别的数量,不触发 Webhook。
- 修改忽略清单只影响之后的记录,已有记录不重算。

### 1.5 接口(控制台 `/api/v1`)

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/releases?projectId=&env=&service=&level=&from=&to=&page=&size=` | 发布记录时间线,新的在前,分页 `{"items","total"}`。`env` 省略 = **全部环境**(与 `/changes`、`/audit` 一致);`level=breaking` 只看有破坏性变更的,`level=warning` 看有破坏性或警告的 |
| GET | `/releases/{id}` | 单条记录,多一个 `changes[]` |
| GET | `/releases/{id}/snapshot?side=old|new` | 下载对应的快照文件(默认 `new`);上一份已被清理时 `NOT_FOUND` |
| GET | `/services/{service}/diff-ignore` | `{"service","rules","updatedBy","updatedAt"}`,没配过时 `rules=""`、其余为 null |
| PUT | `/services/{service}/diff-ignore` | `{"rules"}`;格式错误返回 `VALIDATION`,message 带行号 |

记录:

```json
{"id":12,"env":"prod","envName":"生产","service":"order-service","projectId":1,"projectName":"订单",
 "at":1797000000000,"docVersion":"2.3.0","previousDocVersion":"2.2.0",
 "frameworkVersion":"1.6.0","previousFrameworkVersion":"1.6.0",
 "summary":{"breaking":1,"warning":0,"info":2,"ignored":0}}
```

`changes[]` 每项:`{"level","kind","endpoint","where","field","message","old","new","ignored"}`,与 `csap-apidoc-diff -format json` 的字段一致(空值省略)。

### 1.6 Webhook 事件 `docs.breaking`

一条记录里有未被忽略的 `breaking` 差异时发一次。订阅方式与其它事件相同(可按项目、按环境);服务未分配项目时只发给全局 Webhook。

GENERIC 请求体:

```json
{"event":"docs.breaking","at":1797000000000,"project":{"id":1,"name":"订单"},"change":null,
 "env":{"key":"prod","name":"生产"},
 "items":[{"service":"order-service","ruleKey":null}],
 "release":{"id":12,"service":"order-service","docVersion":"2.3.0","previousDocVersion":"2.2.0",
            "frameworkVersion":"1.6.0","summary":{"breaking":1,"warning":0,"info":2,"ignored":0},
            "changes":[{"kind":"field.removed","endpoint":"...","where":"response","field":"data.id","message":"返回字段被删除:data.id"}],
            "url":"https://team.example.com/releases/12"},
 "text":"[订单 / 生产] 服务 order-service 有 1 处破坏性变更\n- ..."}
```

`release.changes` 只放破坏性的、最多 20 条;`text` 最多列 5 条。`url` 在未配置 `csap.team.public-url` 时为 null。企业微信、钉钉、飞书发 `text`(带链接)。签名、重试同 1.0。

### 1.7 权限

| 能力 | 管理员 | 维护者 | 开发 | 只读 |
|---|---|---|---|---|
| 看发布记录、差异、快照、忽略清单 | 全部 | 所在项目 | 所在项目 | 所在项目 |
| 改忽略清单 | ✓ | 所在项目 | ✗ | ✗ |

按服务**当前**所属项目判断;未分配项目的服务只有管理员能看。无权查看的记录返回 `NOT_FOUND`。

### 1.8 审计

| action | 来源 | 内容 |
|---|---|---|
| `release.breaking` | `SYSTEM` | 出现破坏性变更;带环境、服务、项目,`reason` 写记录 id 和各级别条数 |
| `diff_ignore.update` | `CONSOLE` | 改忽略清单;`before_value` / `after_value` 为改前、改后内容 |

### 1.9 前端

- 菜单新增"发布记录"(`/releases`):跨服务时间线,按当前环境;可按项目、服务、"只看破坏性"筛选;行可展开看差异,破坏性标红。`/releases/{id}`(Webhook 里的链接)打开后定位到这一条。
- 每条记录上可打开该服务的忽略清单(没有权限时只读)。
- Webhook 事件列表增加 `docs.breaking`。

### 1.10 配置

```yaml
csap:
  team:
    releases:
      keep-per-service: 200   # 每个环境、每个服务保留的快照数
```

## 4. API 监控(T4)

服务侧按分钟汇总每个接口的调用次数、错误数和耗时直方图上报,团队版存在主库里,提供页面和阈值告警。服务侧默认关闭。**采集端行为、上报请求、分桶算法、失败处理以仓库 `docs/design/team-integration.md` 第 3 节为准**,本节只写团队版。

### 4.1 表结构(并入 schema 版本 3)

| 表 | 列 | 说明 |
|---|---|---|
| `csap_team_metric_minute` | `env_key`, `service`, `instance_key`(`instanceId#bootId`), `minute_at`, `endpoint_hash`(`method path` 的 SHA-256), `method`, `path`, `req_count`, `s4xx`, `s5xx`, `sum_us`, `max_us`, `hist`(文本 `桶号:次数,…`);主键前 5 列 | 分钟数据,按实例分开存,重复上报覆盖;索引 (`service`,`minute_at`)、(`minute_at`) |
| `csap_team_metric_hour` | `env_key`, `service`, `hour_at`, `endpoint_hash`, `method`, `path`, 同上的计数列与 `hist`;主键前 4 列 | 小时数据,跨实例合并;索引 (`service`,`hour_at`)、(`hour_at`) |
| `csap_team_metric_rule` | `id`, `name`, `project_id` 可空, `service` 可空, `env_key` 可空, `metric`, `threshold_value`, `window_minutes`, `min_requests`, `enabled`, `created_by`, `created_at`, `updated_at` | 告警规则 |
| `csap_team_metric_alert` | `rule_id`, `env_key`, `service`, `endpoint_hash`, `method`, `path`, `value_now`, `since_at`;主键前 4 列 | 正在告警的接口,有行 = 告警中 |

### 4.2 降采样与保留

- 团队版只收 `now - 2h` 到 `now + 5min` 的窗口,所以结束超过 2 小时的整点小时数据不会再变。
- 每 5 分钟把这类小时从分钟表汇总进小时表(每小时一个事务,先删后插,可重复执行),进度记在 `csap_team_setting` 的 `metrics.rollup.until`。
- 分钟数据保留 `minute-retention-days`(默认 7 天),小时数据保留 `hour-retention-days`(默认 90 天),按时间删除。汇总进度落后时(团队版停机后)不删还没汇总的分钟数据。
- 删除服务时删它的监控数据;只删某个环境的地址时删该环境的。

### 4.3 接口(控制台 `/api/v1`)

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/metrics?env=&projectId=&service=&method=&path=&from=&to=` | 汇总、时间序列、接口明细。`env` 省略 = 全部环境;`from`/`to` 毫秒,默认最近 1 小时,最长 90 天 |
| GET | `/metrics/rules` | 能看到的告警规则 |
| POST / PATCH / DELETE | `/metrics/rules[/{id}]` | `{"name","projectId","service","env","metric","threshold","windowMinutes","minRequests","enabled"}` |
| GET | `/metrics/alerts` | 正在告警的接口 |

`GET /metrics` 返回:

```json
{"from":1797000000000,"to":1797003600000,"stepMillis":60000,
 "total":{"count":1200,"s4xx":3,"s5xx":6,"errorRate":0.5,"avgMs":41.2,"p50Ms":30.1,"p95Ms":120.5,"p99Ms":310.0,"maxMs":502.3},
 "series":[{"at":1797000000000,"count":20,"s4xx":0,"s5xx":0,"errorRate":0.0,"p95Ms":118.0,"p99Ms":121.0}],
 "endpoints":[{"service":"order-service","method":"GET","path":"/orders/{id}","count":800,"s4xx":0,"s5xx":6,"errorRate":0.75,"avgMs":40.0,"p50Ms":30.1,"p95Ms":119.0,"p99Ms":300.0,"maxMs":502.3}]}
```

- `errorRate` 是 5xx 占比(百分数);4xx 单列,不算进错误率。
- 时间范围不超过 24 小时且都在分钟数据保留期内时用分钟数据;否则汇总进度之前用小时数据、之后用分钟数据(两段不重叠)。
- `stepMillis`:范围 ≤2h 为 1 分钟,≤12h 为 5 分钟,≤24h 为 15 分钟,≤7d 为 1 小时,≤31d 为 6 小时,更长为 1 天。用到小时数据时至少 1 小时。
- `endpoints` 按调用量取前 500 个;页面上的"慢接口排行"是同一份数据按 P95 / P99 排序。

### 4.4 告警

- 指标 `ERROR_RATE`(5xx 百分比,0–100)、`P95`、`P99`(毫秒)。超过阈值(严格大于)告警。
- 范围:`projectId` 空 = 所有项目(只有管理员能建),`service` 空 = 项目下所有服务,`env` 空 = 所有环境。**按接口逐个判断**。
- 每分钟评估一次,看最近 `windowMinutes`(1–60,默认 5)个完整分钟,截止到上一分钟之前(留一分钟给上报)。窗口内请求数少于 `minRequests`(默认 20)的接口保持原状态。
- 进入告警发一次,恢复发一次,持续超标不重复发。窗口内完全没有请求时静默清除告警状态。删除或停用规则时清除它的状态,不发恢复。
- Webhook 事件 `metrics.alert`:同一规则、环境、服务在一次评估里合并成一条。订阅方式同其它事件。

```json
{"event":"metrics.alert","at":1797000000000,"project":{"id":1,"name":"订单"},"change":null,
 "env":{"key":"prod","name":"生产"},
 "items":[{"service":"order-service","ruleKey":null}],
 "alert":{"state":"firing","ruleId":3,"ruleName":"订单慢接口","metric":"P95","threshold":500,"windowMinutes":5,
          "endpoints":[{"method":"GET","path":"/orders/{id}","value":812.4,"requests":340}],
          "url":"https://team.example.com/monitor?service=order-service"},
 "text":"[订单 / 生产] 服务 order-service 告警:订单慢接口(P95 > 500 ms)\n- GET /orders/{id}:812.4 ms,340 次请求"}
```

`state` 为 `firing` 或 `resolved`;`endpoints` 最多 20 条。

### 4.5 权限与审计

| 能力 | 管理员 | 维护者 | 开发 | 只读 |
|---|---|---|---|---|
| 看监控数据、告警、规则 | 全部 | 所在项目 | 所在项目 | 所在项目 |
| 增改删告警规则 | ✓ | 所在项目的规则 | ✗ | ✗ |

未分配项目的服务只有管理员能看。全局规则所有登录用户可见。审计动作 `metric_rule.create` / `metric_rule.update` / `metric_rule.delete`(来源 `CONSOLE`)。上报本身不写审计。

> 与 T2 细粒度权限合并后:监控数据的可见范围应跟随服务 / 接口的可见性过滤。

### 4.6 配置与容量

```yaml
csap:
  team:
    metrics:
      minute-retention-days: 7
      hour-retention-days: 90
```

分钟表行数约为 `实例数 × 有流量的接口数 × 1440 × 保留天数`。例如 20 个实例、每个 50 个持续有流量的接口、保留 7 天,约 1000 万行;超出主库承受能力时调短 `minute-retention-days`。

### 4.7 前端

菜单"接口监控"(`/monitor`):时间范围(1 小时 / 6 小时 / 24 小时 / 7 天 / 30 天 / 90 天),按项目、服务筛选,跟随当前环境;汇总指标、调用量 / 错误率 / P95·P99 趋势图、接口明细表(按调用量、错误率、P95、P99 排序,即慢接口排行),点接口看它自己的趋势;告警页签管理规则、查看正在告警的接口。Webhook 事件列表增加 `metrics.alert`。

### 4.8 验收(2026-12-13)

脚本:`python3 scripts/metrics-acceptance/run.py`(仓库根目录;需要 JDK 17+、Maven、Go、`ab`,只访问本机,账号令牌随机生成)。它构建团队版,起 Spring Boot 2.7 / Spring Boot 3.2 / Go(gin)三个示例服务,用 `ab` 压测后比对团队版查询接口的结果,再检查关闭采集与团队版不可达两种情况。

接口耗时固定:混合接口每 100 个请求 90 个 200ms、8 个 600ms、2 个 1600ms;两个错误接口 400ms。耗时取这个量级是因为团队版记的是**服务端处理时间**,`ab` 量的是**客户端时间**(多出建连、排队和 `ab` 单线程自身的开销,本机实测通常几毫秒以内),接口太快时这部分固定差值就超过 1%。

结果(Apple M1 Max,测试时机器上还有其他任务,负载均值 4–6):

| 服务 | 接口 | 次数 ab / 团队版 | 4xx / 5xx | 平均 ms(误差) | P50(误差) | P95(误差) | P99(误差) |
|---|---|---|---|---|---|---|---|
| boot2 | mix | 3000 / 3000 | 0 / 0 | 265.0 / 264.4 (-0.21%) | 205.3 / 205.8 (+0.26%) | 605.5 / 602.1 (-0.56%) | 1605.6 / 1597.4 (-0.51%) |
| boot2 | fail500 | 1000 / 1000 | 0 / 1000 | 407.0 / 405.6 (-0.34%) | 407.0 / 403.5 (-0.88%) | 413.8 / 411.6 (-0.51%) | 415.4 / 411.6 (-0.89%) |
| boot2 | fail400 | 1000 / 1000 | 1000 / 0 | 405.0 / 404.3 (-0.16%) | 405.5 / 403.5 (-0.50%) | 410.2 / 407.6 (-0.66%) | 413.5 / 411.6 (-0.44%) |
| boot3 | mix | 3000 / 3000 | 0 / 0 | 265.0 / 264.1 (-0.36%) | 205.2 / 205.8 (+0.29%) | 605.3 / 602.1 (-0.53%) | 1605.2 / 1597.4 (-0.48%) |
| boot3 | fail500 | 1000 / 1000 | 0 / 1000 | 405.0 / 404.2 (-0.19%) | 405.3 / 403.5 (-0.46%) | 411.9 / 407.6 (**-1.05%**) | 417.8 / 415.7 (-0.48%) |
| boot3 | fail400 | 1000 / 1000 | 1000 / 0 | 405.0 / 404.2 (-0.21%) | 405.4 / 403.5 (-0.49%) | 407.3 / 407.6 (+0.05%) | 411.1 / 407.6 (-0.86%) |
| go | mix | 3000 / 3000 | 0 / 0 | 263.0 / 261.9 (-0.43%) | 202.6 / 201.7 (-0.42%) | 602.6 / 602.1 (-0.09%) | 1602.7 / 1597.4 (-0.33%) |
| go | fail500 | 1000 / 1000 | 0 / 1000 | 403.0 / 402.2 (-0.20%) | 403.1 / 403.5 (+0.09%) | 406.5 / 403.5 (-0.74%) | 409.5 / 407.6 (-0.47%) |
| go | fail400 | 1000 / 1000 | 1000 / 0 | 403.0 / 402.2 (-0.21%) | 403.1 / 403.5 (+0.08%) | 406.6 / 403.5 (-0.77%) | 411.0 / 403.5 (**-1.83%**) |

- **次数、错误数完全一致**。
- 耗时 36 项中 34 项误差 ≤1%,2 项超出(1.05%、1.83%),都是 400ms 错误接口的尾部百分位,团队版比 `ab` 小 4–8ms。多次运行超出的项不固定(换接口、换语言),方向都是 `ab` 偏大,符合客户端尾部抖动;分桶本身的误差上限 0.79% 由三端同一组黄金值的单元测试保证。在机器空闲时重跑可能全部通过,本次未验证。

关闭采集 / 开启 / 开启且团队版不可达(空接口,三个实例同时起、轮流压 5 轮 × 30000 次,并发 20,取中位数):

| 服务 | 关闭 req/s | 开启 req/s | 不可达 req/s | 失败请求 |
|---|---|---|---|---|
| boot2 | 95598 | 81444 | 75243 | 0 |
| boot3 | 99245 | 101042 | 86862 | 0 |
| go | 105593 | 104604 | 104992 | 0 |

- 团队版不可达时业务请求全部成功,混合接口 P99 与开启时一致。
- 关闭采集时团队版没有收到任何数据;Java 不注册过滤器,Go net/http 原样返回 `mux`,gin / echo / fiber / chi 的中间件直接放行。
- Go 的吞吐三种情况一致。Java 的吞吐受这台机器负载影响很大(同一场景 5 轮在 4–10 万之间),多次运行里开启采集时快时慢,分辨不出稳定差异;单次记录的开销以微基准为准:Java 约 +50ns(8 线程争用同一接口时约 +100–470ns),Go 约 +75–95ns(8 核争用约 +210ns),不分配额外内存(Go)。

