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

**空接口列表**:抽出来的接口列表为空、而该 (环境, 服务) 最新快照里有接口时,本轮整个跳过——不写快照、不生成记录、不告警。服务刚启动、接口还没扫描完时会这样返回,记下来就是一次"接口全部删除"的误报(全部接口被标记隐藏时抽出来同样为空,按同样处理)。下一次拿到非空列表时仍和原快照比。

没有用"连续几轮都为空才记录"之类的判定:启动耗时没有上限,还要多存状态。代价是服务真的下线全部接口时不会出记录;这种情况通常是整个服务下线,删除服务即可。启动过程中返回**部分**接口的情况不在此判定范围内。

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
- **保存忽略清单时重算**该服务保留着的全部发布记录(所有环境):按新清单重打每条差异的 `ignored`、重新计数。清单按服务配置、不分环境,只重算最新一条会让时间线里新旧口径混在一起,所以全部重算;记录数有上限(每环境 `keep-per-service`),且只用已存的差异明细,不需要重新对比,上一份快照已清理的记录也能算。清单内容没变时保存也会重算,结果不变。
- 重算**不补发、不撤回** `docs.breaking`:通知是当时情况的告知,群消息无法撤回;删掉一条规则时给历史记录补发只会刷屏。`release.breaking` 审计条目同样不追加、不修改,重算结果写在本次 `diff_ignore.update` 的 `reason` 里。
- 记录快照与保存清单按服务互斥,避免正在写入的记录用了旧清单又错过重算。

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
| `diff_ignore.update` | `CONSOLE` | 改忽略清单;`before_value` / `after_value` 为改前、改后内容;`reason` 写重算了几条发布记录,以及破坏性条数变化的记录(`#12 1→0`),超长截断 |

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

## 2. 细粒度权限(T2)

在 1.0 的项目角色(只读 VIEWER / 开发 DEVELOPER / 维护者 MAINTAINER)和管理员之上,加三件事:**服务级角色覆盖**、**接口级敏感标记**、**规则锁定**。不做字段级。服务侧(Java / Go)不需要改动。

### 2.1 有效角色(服务级覆盖)

`有效角色(用户, 服务)` 按顺序判断:

1. 管理员 → MAINTAINER,覆盖和敏感标记对管理员无效;
2. 服务未分配项目 → 无(只有管理员能看);
3. 不是服务当前所属项目的成员 → 无;
4. 有覆盖 → 覆盖值(`VIEWER` / `DEVELOPER` / `MAINTAINER` / `NONE`,`NONE` = 不可见);
5. 否则 → 项目角色。

覆盖可以比项目角色高,也可以低。覆盖按 (服务, 用户) 保存:用户移出项目后保留但不生效,加回来继续生效;服务换项目、删除后同样保留(避免删除再注册就解除限制)。

原来所有"按项目角色判断"的服务级操作改按有效角色判断:

| 能力 | 需要的有效角色 |
|---|---|
| 看服务、文档、规则、历史、差异、发布记录、编辑状态 | VIEWER |
| 建 / 改 / 提交 / 同步修改单、回滚、推广、发评论、上报编辑状态 | DEVELOPER(涉及的**每个**服务) |
| 审批、删别人的评论、撤回别人的修改单 | MAINTAINER(涉及的每个服务;仍不能审批自己提交的) |
| 改服务地址、归属、删除服务、忽略清单、敏感标记与锁定 | MAINTAINER |
| 改角色覆盖 | 项目角色是 MAINTAINER **且**对该服务的有效角色是 MAINTAINER |
| 查审计 / MCP 调用 | DEVELOPER |
| 导出审计 / MCP 调用 | MAINTAINER |

在某个服务上被限制的维护者因此改不了该服务的任何权限,不能自行解除。Webhook、项目成员、项目设置仍按项目角色。

### 2.2 敏感接口与规则锁定

接口用文档里方法的 `key`(与规则键 `ruleKey` 相同,`类全名.方法名`)标识,按 (服务, 接口) 设置,所有环境通用:

- `minRole`:`DEVELOPER` 或 `MAINTAINER`;有效角色低于它的人**看不到**这个接口。不设 = 不敏感。
- `rulesLocked`:只有有效角色为 MAINTAINER 的人(和管理员)能新建、修改、提交、回滚、推广这条规则。开放接口令牌只有在创建者是管理员时才能改锁定的规则。
- 设置时记录该接口的 HTTP 方法和路径,之后每次拉到文档时追加新出现的路径;文档过滤和 MCP 审计过滤按 `key` **或** 方法+路径匹配(类改名后仍然生效于文档)。

因为 `minRole` 最高是 MAINTAINER,维护者看得到所有自己可见服务里的接口。

### 2.3 过滤范围

看不到的服务和接口,按"不存在"处理(单个资源返回 `NOT_FOUND`,列表里不出现,计数不包含):

| 位置 | 处理 |
|---|---|
| `GET /services`、项目的服务数 | 只含可见服务;每项多 `myRole` |
| `GET /docs/search` | 过滤服务和接口后再取前 100 条 |
| `GET /docs/{service}` | 从 `apiList` / `globalApiList` 里去掉看不到的方法,清空的控制器一并去掉;敏感 / 锁定的方法多 `teamMinRole`、`teamRulesLocked` |
| `GET /rules/{service}`、`/item`、`/history`、`/diff` | 过滤规则键;列表项多 `minRole`、`rulesLocked` |
| 修改单列表、详情、评论 | 只要有**一条**看不到的规则,整张修改单按不存在处理(标题、原因、评论都可能提到它);"同一规则的其它修改单"提示同样过滤 |
| `GET /envs/diff`、`/diff/item`、推广 | 只含可见服务和接口。推广"全部差异"时跳过看不到的;包含锁定且无权修改的规则时报错并列出 |
| 发布记录列表、详情、快照下载 | 去掉看不到接口的差异和快照内容,级别计数按过滤后重算;过滤后没有差异的记录不出现 |
| `GET /services/{service}/diff-ignore` | 该服务有自己看不到的接口时返回 `FORBIDDEN`(清单里可能写着接口名) |
| 审计列表、详情、导出 | 去掉不够角色的服务、看不到的规则键、不可见修改单的记录,以及(有看不到接口时)该服务的忽略清单修改记录 |
| MCP 调用列表、导出 | 去掉不够角色的服务;敏感接口按记录的方法+路径匹配 `target` 去掉;没记录到路径时,整个服务的 MCP 记录对看不到它的人隐藏 |
| 编辑中提示 | 过滤规则键 |
| 接口监控 | 见 [4.5](#45-权限与审计) |

Webhook 是项目级集成,不按接收人过滤,但**敏感接口**的内容统一打码:`items[].ruleKey` 和 `text` 里的规则键换成 `(敏感接口)`,`docs.breaking` 里这些接口的差异只计数、不列内容。

限制:全局枚举列表(`docEnumList` / `enumList`)不过滤;服务自己的文档页、DevTools 和直接写库不归团队版控制;已删除服务的敏感规则历史只有管理员能看。

### 2.4 接口(控制台 `/api/v1`)

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/services/{service}/permissions` | `{"service","projectId","canManageMembers","members":[{"userId","username","displayName","projectRole","override","effectiveRole"}],"apis":[{"apiKey","title","methods","paths","minRole","rulesLocked","updatedBy","updatedAt","inDoc"}]}`。`apis` = 文档里的接口 ∪ 已设置过的。需要有效 MAINTAINER |
| PUT | `/services/{service}/permissions/members/{userId}` | `{"role": "VIEWER"\|"DEVELOPER"\|"MAINTAINER"\|"NONE"\|null}`,null = 取消覆盖。目标必须是项目成员且不是管理员 |
| PUT | `/services/{service}/permissions/api` | `{"apiKey","minRole": "DEVELOPER"\|"MAINTAINER"\|null,"rulesLocked": bool}`,两项都为空即删除设置 |

### 2.5 表结构(仍是 schema 版本 3)

| 表 | 列 |
|---|---|
| `csap_team_service_role` | `service` VARCHAR(128), `user_id` BIGINT, `role` VARCHAR(16), `updated_by` VARCHAR(128), `updated_at` BIGINT;PK (`service`,`user_id`) |
| `csap_team_api_acl` | `service` VARCHAR(128), `api_key` VARCHAR(512), `min_role` VARCHAR(16) 可空, `rules_locked` SMALLINT, `methods` VARCHAR(255) 可空, `paths`(大文本,可空), `updated_by` VARCHAR(128), `updated_at` BIGINT;PK (`service`,`api_key`) |

已经是版本 3 但缺这些表的库(1.6 开发期间建的),启动时补执行 `upgrade/3`(脚本可重复执行)。

### 2.6 审计

| action | 内容 |
|---|---|
| `permission.service_role` | 带项目、服务;`before_value` / `after_value` 为改前改后的覆盖值,`reason` 为用户名 |
| `permission.api` | 带项目、服务、规则键;`before_value` / `after_value` 为 `{"minRole","rulesLocked"}` |

## 3. SSO 登录(T3)

标准 OIDC 授权码流程 + PKCE(S256)。提供方只在配置文件里定义(client secret 不进库、不出现在接口和日志里)。不做 LDAP。

### 3.1 配置

```yaml
csap:
  team:
    public-url: https://team.example.com   # 配了 OIDC 时必填,回调地址由它拼出
    auth:
      local-login: true                    # false = 关闭本地密码登录
      emergency-admins: []                 # 关闭本地登录后仍可用密码登录的管理员用户名;空 = 任何管理员
      oidc:
        max-session-hours: 12              # SSO 会话最长时间,到点必须重新走提供方
        providers:
          - id: keycloak                   # [a-z0-9-]{1,32},写进回调地址和账号绑定,定了不要改
            name: 公司账号                  # 登录按钮文字
            issuer: https://sso.example.com/realms/acme
            client-id: csap-team
            client-secret: ${OIDC_SECRET:} # 空 = 公共客户端(仅 PKCE)
            scopes: [openid, profile, email]
            username-claim: preferred_username
            display-name-claim: name
            groups-claim: groups
            auto-create: true              # 首次登录自动建账号
            link-by-username: false        # true:同名的本地非管理员账号直接绑定
            allowed-groups: []             # 非空 = 只有这些组能登录
            admin-groups: []               # 这些组的人是管理员
            mappings:
              - { group: order-dev, project: 订单, role: DEVELOPER }
```

回调地址:`{public-url}/api/v1/auth/oidc/{id}/callback`。授权、令牌、密钥、登出端点从 `{issuer}/.well-known/openid-configuration` 读取。

### 3.2 流程与校验

1. `GET /auth/oidc/{id}/start?returnTo=/path`:生成 `state`、`nonce`、`code_verifier`(存主库表 `csap_team_oidc_state` 10 分钟,见下),写 `CSAP_TEAM_OIDC` Cookie(HttpOnly、SameSite=Lax)绑定浏览器,302 到授权端点。`returnTo` 只接受站内路径。
2. 回调:校验 `state` 与 Cookie,一次性使用(删掉那一行的请求才拿得到);用 code + `code_verifier` 换令牌;校验 ID Token 的签名(JWKS,只接受 RS256/384/512、ES256/384/512)、`iss`、`aud`(多个时还要 `azp`)、`exp`、`nonce`。ID Token 里没有用户名或组时再读 userinfo(`sub` 必须一致)。
3. 成功后签发和本地登录相同的会话 Cookie,跳 `returnTo`;失败跳 `/login?ssoError=<code>`,原因记审计,不把提供方的原文带给浏览器。`state` 校验不过的只记日志不记审计(这种请求免登录就能构造,避免刷审计链)。

进行中状态的存法:团队版重启后未完成的登录仍能走完。库里只放 `state` 和浏览器 Cookie 的 SHA-256;`code_verifier` 用 AES-256-GCM 加密,密钥由原始 `state` 派生(`state` 不入库,只拿到数据库解不开,也不用另配密钥);`nonce`、`returnTo` 是明文。取出即删除;过期行每 5 分钟清理一次;进行中的总数上限约 10000,满了返回 `LOCKED`。状态入库**不代表支持多实例**,团队版整体仍只支持单实例。

`ssoError`:`state`(过期或重复)、`provider`(提供方报错或不可达)、`token`(ID Token 校验失败)、`denied`(不在 allowed-groups)、`no_account`(auto-create=false)、`disabled`(账号停用)。

### 3.3 账号与权限映射

- 账号按 (提供方 id, `sub`) 绑定。第一次登录:`link-by-username` 且存在同名**非管理员**账号时绑定它;否则 `auto-create` 时建新账号(用户名取 `username-claim`,去掉不允许的字符,重名加 `-2`、`-3`)。SSO 建的账号没有可用密码。
- **每次**登录按组同步:
  - `mappings` 命中的项目按最高角色加入或更新;组没了就移出。只动 SSO 自己加的成员关系;管理员在控制台手工改过的,以手工为准,之后不再动它。
  - `admin-groups` 命中则设为管理员;离开组时只撤销由 SSO 授予的管理员(最后一个管理员不撤)。
  - 项目按名称匹配,不存在的项目忽略并打日志。

### 3.4 本地登录与应急账号

`local-login=false` 时,`POST /auth/login` 只接受应急管理员(`emergency-admins` 名单内且是管理员;名单为空时任何管理员),其它账号返回 `FORBIDDEN`,message 提示用 SSO。改密码、令牌不受影响。

### 3.5 会话、审计、登出

- 会话里记登录方式 `password` / `oidc:{id}`;`GET /auth/me` 多 `loginMethod`、`hasPassword`。
- 审计 `auth.login`、`auth.login.failed`、`auth.logout` 的 `reason` 带 `method=...`;自动建账号记 `user.create`,组同步引起的变化记 `member.update` / `member.remove` / `user.update`,来源 `SYSTEM`。
- `POST /auth/logout` 清 Cookie;SSO 会话且提供方有 `end_session_endpoint` 时返回 `{"logoutUrl"}`,前端跳过去一起退出提供方。

### 3.6 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/auth/methods` | 免登录。`{"localLogin":bool,"providers":[{"id","name"}]}` |
| GET | `/auth/oidc/{id}/start` | 免登录,302 |
| GET | `/auth/oidc/{id}/callback` | 免登录,302 |

### 3.7 表结构(schema 版本 3)

| 表 | 列 |
|---|---|
| `csap_team_oidc_identity` | `provider` VARCHAR(32), `subject` VARCHAR(255), `user_id` BIGINT, `created_at` BIGINT, `last_login_at` BIGINT;PK (`provider`,`subject`) |
| `csap_team_oidc_grant` | `user_id` BIGINT, `provider` VARCHAR(32), `project_id` BIGINT(0 = 管理员), `role` VARCHAR(16);PK (`user_id`,`provider`,`project_id`) |
| `csap_team_oidc_state` | `state_hash` VARCHAR(64) PK, `provider` VARCHAR(32), `browser_hash` VARCHAR(64), `nonce` VARCHAR(64), `verifier_enc` VARCHAR(255), `return_to` 长文本, `expires_at` BIGINT;索引 (`expires_at`) |

### 3.8 企业微信 / 钉钉 / 飞书

三家的扫码登录都不是标准 OIDC(没有 ID Token / discovery),团队版不直接对接。接法是中间放一个身份代理(Keycloak、Authing、Casdoor 等):代理用各家的开放平台接口认证,对团队版表现为标准 OIDC。步骤写在 [../sso.md](../sso.md)。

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

可见范围与第 2 节一致,按**服务上的有效角色**判断:

| 内容 | 处理 |
|---|---|
| 概览、趋势、接口明细(含慢接口排行) | 只含可见服务;看不到的敏感接口不进任何统计(总数、趋势、排行都不计),按方法和路径查它返回空 |
| 正在告警的接口 | 只含可见服务,去掉看不到的敏感接口 |
| 告警规则列表 | 全局规则所有登录用户可见;项目规则项目成员可见;指定了服务的规则还要能看到那个服务 |
| 增改删全局规则 | 管理员 |
| 增改删项目规则(不指定服务) | 项目维护者 |
| 增改删指定服务的规则 | 对该服务的有效角色是 MAINTAINER(覆盖升上来的可以,被降级的不行);看不到服务返回 `NOT_FOUND`。修改时新旧两个范围都要有权限 |
| Webhook `metrics.alert` | 敏感接口只计数(`alert.sensitiveEndpoints`、`text` 里的"(敏感接口)N 个"),不写方法和路径 |

监控数据只有"方法 + 路由模板",敏感接口按敏感设置记录的方法和路径匹配(路径变量名不参与比较,`HEAD` 按 `GET`);某条设置还没记到路径时,该服务的监控数据对看不到它的人整个隐藏(与 MCP 调用记录一致)。

审计动作 `metric_rule.create` / `metric_rule.update` / `metric_rule.delete`(来源 `CONSOLE`)。上报本身不写审计。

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

**判定标准**(2026-12-13 定):次数、错误数完全一致;平均值、P50 误差 ≤ 1%;P95、P99 是尾部,误差 ≤ 1% + 该耗时处一个直方图桶宽(见 `docs/design/team-integration.md` 3.2,200–1600 ms 处约 1%,合计约 2%)。尾部放宽是因为分桶精度约 1%,而且 `ab` 在客户端计时,尾部会多出建连和排队的时间。

结果(Apple M1 Max,机器空闲,2026-12-13 合并 T2/T3 后重跑,全部通过):

| 服务 | 接口 | 次数 ab / 团队版 | 4xx / 5xx | 平均 ms(误差) | P50 ms(误差) | P95 ms(误差) | P99 ms(误差) |
|---|---|---|---|---|---|---|---|
| boot2 | `GET /accept/mix/{id}` | 3000 / 3000 | 0 / 0 | 264.0 / 263.6 (-0.16%) | 204.9 / 203.8 (-0.53%) | 605.2 / 602.1 (-0.51%) | 1605.0 / 1597.4 (-0.47%) |
| boot2 | `GET /accept/fail500` | 1000 / 1000 | 0 / 1000 | 404.0 / 403.8 (-0.05%) | 404.9 / 403.5 (-0.36%) | 405.8 / 403.5 (-0.58%) | 406.1 / 403.5 (-0.64%) |
| boot2 | `GET /accept/fail400` | 1000 / 1000 | 1000 / 0 | 404.0 / 403.8 (-0.05%) | 404.9 / 403.5 (-0.35%) | 405.8 / 403.5 (-0.57%) | 406.2 / 403.5 (-0.67%) |
| boot3 | `GET /accept/mix/{id}` | 3000 / 3000 | 0 / 0 | 265.0 / 264.1 (-0.33%) | 205.2 / 205.8 (+0.29%) | 605.2 / 602.1 (-0.52%) | 1605.2 / 1597.4 (-0.49%) |
| boot3 | `GET /accept/fail500` | 1000 / 1000 | 0 / 1000 | 406.0 / 404.6 (-0.35%) | 405.7 / 403.5 (-0.56%) | 410.9 / 407.6 (-0.80%) | 413.3 / 411.6 (-0.40%) |
| boot3 | `GET /accept/fail400` | 1000 / 1000 | 1000 / 0 | 407.0 / 405.2 (-0.45%) | 406.6 / 403.5 (-0.77%) | 411.9 / 407.6 (-1.06%) | 416.0 / 411.6 (-1.04%) |
| go | `GET /accept/mix/{id}` | 3000 / 3000 | 0 / 0 | 261.0 / 260.6 (-0.15%) | 200.9 / 199.7 (-0.58%) | 601.0 / 602.1 (+0.19%) | 1601.3 / 1597.4 (-0.24%) |
| go | `GET /accept/fail500` | 1000 / 1000 | 0 / 1000 | 402.0 / 401.6 (-0.09%) | 402.0 / 399.4 (-0.64%) | 406.1 / 403.5 (-0.66%) | 408.8 / 407.6 (-0.31%) |
| go | `GET /accept/fail400` | 1000 / 1000 | 1000 / 0 | 403.0 / 401.7 (-0.32%) | 402.4 / 403.5 (+0.26%) | 406.9 / 403.5 (-0.84%) | 409.5 / 407.6 (-0.47%) |

- **次数、错误数完全一致**;平均值、P50 全部 ≤ 1%;尾部最大 1.06%(boot3 400 错误接口 P95),在放宽后的容差内。`ab` 减团队版的绝对差 -1.1 ~ +7.8 ms。
- 之前机器有其他负载时,曾出现过一次 P99 误差 2.87%(`ab` 423.8 ms,团队版 411.6 ms),多出的 12 ms 是 `ab` 客户端的尾部抖动,超过一个桶宽;空闲时重跑没有再出现。

关闭采集 / 开启 / 开启且团队版不可达(空接口,三个实例同时起、轮流压 5 轮 × 30000 次,并发 20,取中位数):

| 服务 | 场景 | 失败 / 非 2xx | 空接口 req/s 中位数(范围) | 空接口 P99 ms | 混合接口 P99 ms |
|---|---|---|---|---|---|
| boot2 | 关闭采集 | 0 | 68328 (50594–97047) | 0.7 | 1607 |
| boot2 | 开启采集 | 0 | 71148 (49930–100784) | 0.7 | 1605 |
| boot2 | 开启采集,团队版不可达 | 0 | 82111 (45194–99603) | 0.5 | 1606 |
| boot3 | 关闭采集 | 0 | 96024 (45474–103790) | 0.6 | 1606 |
| boot3 | 开启采集 | 0 | 100035 (53989–101951) | 0.4 | 1606 |
| boot3 | 开启采集,团队版不可达 | 0 | 98528 (59972–101939) | 0.4 | 1606 |
| go | 关闭采集 | 0 | 104058 (103211–106276) | 0.4 | 1602 |
| go | 开启采集 | 0 | 104446 (103649–104652) | 0.4 | 1602 |
| go | 开启采集,团队版不可达 | 0 | 104991 (103469–105313) | 0.4 | 1602 |

- 团队版不可达时业务请求全部成功,混合接口 P99 与开启时一致。
- 关闭采集时团队版没有收到任何数据;Java 不注册过滤器,Go net/http 原样返回 `mux`,gin / echo / fiber / chi 的中间件直接放行。
- Go 的吞吐三种情况一致。Java 的吞吐受这台机器负载影响很大(同一场景 5 轮在 4–10 万之间),多次运行里开启采集时快时慢,分辨不出稳定差异;单次记录的开销以微基准为准:Java 约 +50ns(8 线程争用同一接口时约 +100–470ns),Go 约 +75–95ns(8 核争用约 +210ns),不分配额外内存(Go)。

