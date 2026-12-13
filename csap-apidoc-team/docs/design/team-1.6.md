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
