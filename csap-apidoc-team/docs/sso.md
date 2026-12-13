# 单点登录(OIDC,1.6)

团队版支持标准 OpenID Connect 授权码流程 + PKCE(S256),可以同时配置多个提供方。不做 LDAP(需要的话让身份代理去接 LDAP,见下文)。接口和校验细节见 [设计契约](design/team-1.6.md) 第 3 节。

## 配置

```yaml
csap:
  team:
    public-url: https://team.example.com      # 配了 OIDC 时必填;回调地址由它拼出
    auth:
      local-login: true                       # false = 关闭本地密码登录
      emergency-admins: [admin]               # 关闭后仍可用密码登录的管理员;空 = 任何管理员
      oidc:
        max-session-hours: 12                 # SSO 会话最长时间
        providers:
          - id: keycloak                      # [a-z0-9-],写进回调地址和账号绑定,定了不要改
            name: 公司账号                     # 登录按钮文字
            issuer: https://sso.example.com/realms/acme
            client-id: csap-team
            client-secret: ${CSAP_TEAM_OIDC_SECRET}   # 不写 = 公共客户端(仅 PKCE)
            admin-groups: [apidoc-admins]
            mappings:
              - { group: order-dev, project: 订单, role: DEVELOPER }
              - { group: order-lead, project: 订单, role: MAINTAINER }
```

在提供方登记的回调地址:`{public-url}/api/v1/auth/oidc/{id}/callback`,例如 `https://team.example.com/api/v1/auth/oidc/keycloak/callback`。
登出后返回地址:`{public-url}/login`。

| 配置项(`providers[]`) | 默认值 | 说明 |
|---|---|---|
| `id` / `issuer` / `client-id` | 必填 | `issuer` 必须与 `{issuer}/.well-known/openid-configuration` 里的一致 |
| `client-secret` | 空 | 放环境变量;不进数据库、接口和日志 |
| `scopes` | `openid, profile, email` | 提供方要单独的 scope 才给 groups 时,加在这里 |
| `username-claim` / `display-name-claim` / `groups-claim` | `preferred_username` / `name` / `groups` | ID Token 里没有时从 userinfo 读 |
| `auto-create` | `true` | 首次登录自动建账号 |
| `link-by-username` | `false` | 绑定同名的本地非管理员账号,见下文风险 |
| `allowed-groups` | 空 | 非空时只有这些组能登录 |
| `admin-groups` | 空 | 这些组的人是团队版管理员 |
| `mappings` | 空 | 组 → 项目(按名称)和角色;项目要先在控制台建好 |

配置错误(缺 `public-url`、id 重复、角色写错等)会让团队版启动失败。

**先完成首次初始化**(建出第一个本地管理员),SSO 才可用。

## 账号与权限

- 账号按"提供方 + `sub`"绑定,提供方里改用户名不会变成另一个人。重名时新账号加 `-2`、`-3`。SSO 建的账号没有密码。
- 每次登录按组同步项目角色和管理员身份。**只改 SSO 自己给出的关系**:管理员在控制台手工加、改、移除过的,以手工为准。最后一个管理员不会被组同步降级。
- 停用账号后该账号立即无法访问,SSO 也登不进。
- 在提供方里停用某人,**已经登录的会话不会立即失效**,最长到 `max-session-hours`。要马上收回权限,在团队版里停用该账号。
- `link-by-username` 会把"提供方说他叫这个名字"当作身份依据。只在用户名由你们统一分配、用户不能自己改的提供方上打开。管理员账号永远不会自动绑定。

## 关闭本地密码登录

`auth.local-login: false` 后,登录页只显示 SSO 按钮,另有"管理员应急登录"入口。只有应急管理员能用密码登录;提供方故障时用它进来。请保留至少一个有强密码的应急管理员,并演练一次。开放接口的令牌不受影响。

## Keycloak 配置步骤

1. 在 realm 里新建客户端:类型 OpenID Connect,Client authentication 打开,只启用 Standard flow。
2. Valid redirect URIs 填回调地址;Valid post logout redirect URIs 填 `{public-url}/login`。
3. Advanced 里把 PKCE Code Challenge Method 设为 `S256`。
4. 给客户端加 mapper:类型 **Group Membership**,Token Claim Name `groups`,关闭 **Full group path**(否则组名带 `/` 前缀,要在 `mappings` 里照样写上)。
5. 把 Credentials 页的 secret 放进环境变量,`issuer` 填 `https://<keycloak>/realms/<realm>`。

集成测试对 Keycloak 26.8 跑过登录、组映射和登出(默认跳过,需要本机 Docker 和镜像):

```bash
mvn test -DskipTests=false -Dcsap.keycloak.it=true -Dtest=KeycloakSsoIT -Dsurefire.failIfNoSpecifiedTests=false
```

## 企业微信、钉钉、飞书

这三家的扫码登录不是标准 OIDC(没有 ID Token 和 discovery),团队版不直接对接。接法是在中间放一个身份代理:

```
团队版 ──OIDC──> 身份代理(Casdoor / Authing / Keycloak + 扩展等)──开放平台接口──> 企业微信 / 钉钉 / 飞书
```

1. 在对应开放平台建企业自建应用,把可信域名和回调地址指向身份代理。
2. 在身份代理里添加该平台作为登录来源。
3. 在身份代理里建一个 OIDC 客户端给团队版,按上面的"配置"填写。
4. 让身份代理把部门或角色放进 `groups` 声明,再用 `mappings` 映射到项目。

各产品对这三家的支持程度不同,以其官方文档为准;本项目没有逐一实测。

## 排查

登录失败跳回 `/login?ssoError=...`,详细原因在审计(动作 `auth.login.failed`)和服务日志里。

| ssoError | 常见原因 |
|---|---|
| `state` | 页面停留超过 10 分钟、重复提交、团队版刚重启(进行中的登录只存内存),或访问地址与 `public-url` 不是同一个域名 |
| `provider` | 提供方不可达、client secret 错误、`issuer` 与 discovery 不一致 |
| `token` | 签名算法不受支持(只接受 RS/ES)、服务器时间偏差过大、`aud` 不符 |
| `denied` | 不在 `allowed-groups` |
| `no_account` | `auto-create: false` 且没有可绑定的账号 |
| `disabled` | 账号已停用 |
