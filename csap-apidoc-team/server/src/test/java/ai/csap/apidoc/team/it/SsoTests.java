package ai.csap.apidoc.team.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import ai.csap.apidoc.team.support.AbstractIT;
import ai.csap.apidoc.team.support.Api;
import ai.csap.apidoc.team.support.MockOidc;
import com.fasterxml.jackson.databind.JsonNode;

/** 契约 team-1.6 第 3 节,对着测试内置的 OIDC 提供方。H2、MySQL 8、PostgreSQL 16 各跑一遍。 */
public abstract class SsoTests extends AbstractIT {

    static final MockOidc IDP = new MockOidc();
    static final String PUBLIC_URL = "http://team.test";

    @DynamicPropertySource
    static void sso(DynamicPropertyRegistry r) {
        r.add("csap.team.public-url", () -> PUBLIC_URL + "/");
        provider(r, 0, "main");
        r.add("csap.team.auth.oidc.providers[0].name", () -> "公司账号");
        r.add("csap.team.auth.oidc.providers[0].admin-groups", () -> "team-admins");
        mapping(r, 0, 0, "order-dev", "SSO订单", "DEVELOPER");
        mapping(r, 0, 1, "order-lead", "SSO订单", "MAINTAINER");
        mapping(r, 0, 2, "pay", "SSO支付", "VIEWER");
        mapping(r, 0, 3, "ghost", "没有这个项目", "VIEWER");
        provider(r, 1, "strict");
        r.add("csap.team.auth.oidc.providers[1].auto-create", () -> "false");
        r.add("csap.team.auth.oidc.providers[1].link-by-username", () -> "true");
        r.add("csap.team.auth.oidc.providers[1].allowed-groups", () -> "staff");
    }

    private static void provider(DynamicPropertyRegistry r, int i, String id) {
        String p = "csap.team.auth.oidc.providers[" + i + "].";
        r.add(p + "id", () -> id);
        r.add(p + "issuer", IDP::issuer);
        r.add(p + "client-id", () -> IDP.clientId);
        r.add(p + "client-secret", () -> IDP.clientSecret);
    }

    private static void mapping(DynamicPropertyRegistry r, int provider, int i, String group, String project, String role) {
        String p = "csap.team.auth.oidc.providers[" + provider + "].mappings[" + i + "].";
        r.add(p + "group", () -> group);
        r.add(p + "project", () -> project);
        r.add(p + "role", () -> role);
    }

    @BeforeEach
    void reset() {
        IDP.reset();
    }

    static Map<String, Object> claims(String sub, String username, String... groups) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sub", sub);
        m.put("preferred_username", username);
        m.put("name", "姓名" + username);
        m.put("groups", List.of(groups));
        return m;
    }

    /** 走完一次登录,返回回调响应;会话在 browser 的 Cookie 里。 */
    Api.Resp signIn(Api browser, String provider, Map<String, Object> claims, String query) {
        Api.Resp start = browser.get("/api/v1/auth/oidc/" + provider + "/start" + query);
        assertEquals(302, start.status(), start.text());
        return browser.get(IDP.authorize(start.header("Location"), claims));
    }

    Api signedIn(String provider, Map<String, Object> claims) {
        Api browser = new Api(port);
        Api.Resp r = signIn(browser, provider, claims, "");
        assertEquals(PUBLIC_URL + "/", r.header("Location"));
        return browser;
    }

    private void assertRefused(String code, String provider, Map<String, Object> claims) {
        Api browser = new Api(port);
        Api.Resp r = signIn(browser, provider, claims, "");
        assertEquals(PUBLIC_URL + "/login?ssoError=" + code, r.header("Location"));
        assertEquals(401, browser.get("/api/v1/auth/me").status());
    }

    private long project(Api admin, String name) {
        for (JsonNode p : admin.get("/api/v1/projects").json()) {
            if (name.equals(p.get("name").asText())) {
                return p.get("id").asLong();
            }
        }
        Api.Resp r = admin.post("/api/v1/projects", Map.of("name", name));
        assertEquals(200, r.status(), r.text());
        return r.json().get("id").asLong();
    }

    private static Map<String, String> roles(Api user) {
        Map<String, String> out = new LinkedHashMap<>();
        user.get("/api/v1/auth/me").json().get("projects").forEach(p -> out.put(p.get("name").asText(), p.get("role").asText()));
        return out;
    }

    @Test
    void methodsAndStartUsePkceWithoutLeakingSecrets() {
        admin();
        Api anon = new Api(port);
        Api.Resp m = anon.get("/api/v1/auth/methods");
        assertEquals(200, m.status());
        assertTrue(m.json().get("localLogin").asBoolean());
        assertEquals("公司账号", m.json().get("providers").get(0).get("name").asText());
        assertEquals("strict", m.json().get("providers").get(1).get("name").asText());
        assertFalse(m.text().contains(IDP.clientSecret) || m.text().contains(IDP.issuer()), m.text());

        Api.Resp start = anon.get("/api/v1/auth/oidc/main/start");
        Map<String, String> q = MockOidc.form(java.net.URI.create(start.header("Location")).getRawQuery());
        assertEquals("code", q.get("response_type"));
        assertEquals("S256", q.get("code_challenge_method"));
        assertEquals("openid profile email", q.get("scope"));
        assertEquals(PUBLIC_URL + "/api/v1/auth/oidc/main/callback", q.get("redirect_uri"));
        assertNotNull(q.get("state"));
        assertNotNull(q.get("nonce"));
        assertFalse(start.header("Location").contains(IDP.clientSecret));
        String cookie = start.header("Set-Cookie");
        assertTrue(cookie.startsWith("CSAP_TEAM_OIDC=") && cookie.contains("HttpOnly") && cookie.contains("SameSite=Lax"), cookie);
        assertEquals(404, anon.get("/api/v1/auth/oidc/nope/start").status());
    }

    @Test
    void pendingLoginIsKeptInTheDatabaseAndConsumedByTheCallback(@Autowired javax.sql.DataSource dataSource) {
        admin();
        JdbcTemplate j = new JdbcTemplate(dataSource);
        j.update("DELETE FROM csap_team_oidc_state");
        String name = unique("db");
        Api browser = new Api(port);
        Api.Resp start = browser.get("/api/v1/auth/oidc/main/start");
        assertEquals(1, j.queryForObject("SELECT COUNT(*) FROM csap_team_oidc_state", Integer.class));
        String callback = IDP.authorize(start.header("Location"), claims("sub-" + name, name));
        assertEquals(PUBLIC_URL + "/", browser.get(callback).header("Location"));
        assertEquals(0, j.queryForObject("SELECT COUNT(*) FROM csap_team_oidc_state", Integer.class));
        assertEquals(PUBLIC_URL + "/login?ssoError=state", browser.get(callback).header("Location"), "不能重放");
    }

    @Test
    void firstLoginCreatesAccountAndMapsGroups() {
        Api admin = admin();
        long order = project(admin, "SSO订单");
        project(admin, "SSO支付");
        String name = unique("sso");
        Api browser = new Api(port);
        Api.Resp r = signIn(browser, "main", claims("sub-" + name, name, "order-dev", "order-lead", "pay", "ghost"),
                "?returnTo=%2Frules%2Fa%3Fkey%3Dx");
        assertEquals(302, r.status(), r.text());
        assertEquals(PUBLIC_URL + "/rules/a?key=x", r.header("Location"));

        JsonNode me = browser.get("/api/v1/auth/me").json();
        assertEquals(name, me.get("username").asText());
        assertEquals("姓名" + name, me.get("displayName").asText());
        assertEquals("MEMBER", me.get("orgRole").asText());
        assertEquals("oidc:main", me.get("loginMethod").asText());
        assertFalse(me.get("hasPassword").asBoolean());
        assertEquals(Map.of("SSO订单", "MAINTAINER", "SSO支付", "VIEWER"), roles(browser));
        // 没有可用密码
        assertEquals(401, new Api(port).post("/api/v1/auth/login", Map.of("username", name, "password", "!sso:")).status());

        assertEquals("method=oidc:main", auditList(admin, "action=auth.login&actor=" + name).get("items").get(0).get("reason").asText());
        assertTrue(auditList(admin, "action=user.create&size=50").toString().contains(name));
        assertTrue(auditList(admin, "action=member.update&projectId=" + order).toString().contains(name));

        Api.Resp out = browser.post("/api/v1/auth/logout", null);
        assertTrue(out.json().get("logoutUrl").asText().startsWith(IDP.issuer() + "/logout?client_id=csap-team&post_logout_redirect_uri="),
                out.text());
        assertEquals(401, browser.get("/api/v1/auth/me").status());
        assertEquals("method=oidc:main", auditList(admin, "action=auth.logout&actor=" + name).get("items").get(0).get("reason").asText());
        assertTrue(admin.get("/api/v1/audit/verify").json().get("ok").asBoolean());
    }

    @Test
    void groupSyncOnlyTouchesWhatSsoGrantedAndManualEditsWin() {
        Api admin = admin();
        long order = project(admin, "SSO订单");
        long pay = project(admin, "SSO支付");
        String name = unique("sync");
        String sub = "sub-" + name;
        Api user = signedIn("main", claims(sub, name, "order-dev", "pay"));
        long id = user.get("/api/v1/auth/me").json().get("id").asLong();
        assertEquals(Map.of("SSO订单", "DEVELOPER", "SSO支付", "VIEWER"), roles(user));

        // 组变化:订单升级,支付移出;账号按 sub 认,提供方改了用户名也还是同一个
        user = signedIn("main", claims(sub, name + "renamed", "order-lead"));
        assertEquals(id, user.get("/api/v1/auth/me").json().get("id").asLong());
        assertEquals(Map.of("SSO订单", "MAINTAINER"), roles(user));

        // 管理员手工改过的不再跟着组走,包括手工移除
        member(admin, order, new U(user, id, name), "VIEWER");
        member(admin, pay, new U(user, id, name), "DEVELOPER");
        user = signedIn("main", claims(sub, name, "order-lead", "pay"));
        assertEquals(Map.of("SSO订单", "VIEWER", "SSO支付", "DEVELOPER"), roles(user));
        user = signedIn("main", claims(sub, name));
        assertEquals(Map.of("SSO订单", "VIEWER", "SSO支付", "DEVELOPER"), roles(user), "组没了也不动手工的");
        assertEquals(200, admin.delete("/api/v1/projects/" + order + "/members/" + id).status());
        user = signedIn("main", claims(sub, name, "order-lead"));
        assertEquals(Map.of("SSO支付", "DEVELOPER"), roles(user), "手工移除的不再加回");

        // 管理员组
        user = signedIn("main", claims(sub, name, "team-admins"));
        assertEquals("ADMIN", user.get("/api/v1/auth/me").json().get("orgRole").asText());
        user = signedIn("main", claims(sub, name));
        assertEquals("MEMBER", user.get("/api/v1/auth/me").json().get("orgRole").asText());

        // 停用后不能登录,已有会话立即失效
        assertEquals(200, admin.patch("/api/v1/users/" + id, Map.of("status", "DISABLED")).status());
        assertEquals(401, user.get("/api/v1/auth/me").status());
        assertRefused("disabled", "main", claims(sub, name));
    }

    @Test
    void accountLinkingNeverTakesOverAdminsAndNamesDoNotCollide() {
        Api admin = admin();
        U local = newUser(admin, "MEMBER");
        // main 没开 link-by-username:同名另建账号
        Api other = signedIn("main", claims("sub-x-" + local.username(), local.username()));
        assertEquals(local.username() + "-2", other.get("/api/v1/auth/me").json().get("username").asText());
        // strict 开了:绑定到同名普通账号,密码仍可用
        Api linked = signedIn("strict", claims("sub-y-" + local.username(), local.username(), "staff"));
        JsonNode me = linked.get("/api/v1/auth/me").json();
        assertEquals(local.id(), me.get("id").asLong());
        assertTrue(me.get("hasPassword").asBoolean());
        // 同名的另一个 sub 不能再绑到已绑定的账号上
        assertRefused("no_account", "strict", claims("sub-z-" + local.username(), local.username(), "staff"));
        // 管理员账号不自动绑定
        assertRefused("no_account", "strict", claims("sub-admin", "admin", "staff"));
        // 不在允许的组里
        assertRefused("denied", "strict", claims("sub-n", unique("n"), "other"));
        // 用户名里不允许的字符去掉
        Api odd = signedIn("main", claims("sub-odd-" + local.username(), "张 三 " + local.username() + "!"));
        assertTrue(odd.get("/api/v1/auth/me").json().get("username").asText().startsWith(local.username()));
        assertTrue(auditList(admin, "action=auth.login.failed&size=50").toString().contains("method=oidc:strict; denied"));
    }

    @Test
    void badTokensAreRejected() {
        admin();
        Map<String, Object> c = claims("sub-bad", unique("bad"));
        for (Map.Entry<String, Object> bad : Map.<String, Object>of("nonce", "other", "aud", "someone-else",
                "iss", "http://evil.invalid", "exp", 1_000L, "sub", "", "azp", "someone-else").entrySet()) {
            IDP.tamper = x -> {
                x.put(bad.getKey(), bad.getValue());
                return x;
            };
            assertRefused("token", "main", c);
        }
        IDP.tamper = x -> {
            x.put("aud", List.of(IDP.clientId, "second"));
            return x;
        };
        assertRefused("token", "main", c);
        IDP.reset();
        for (String alg : List.of("none", "HS256")) {
            IDP.alg = alg;
            assertRefused("token", "main", c);
        }
        IDP.reset();
        IDP.wrongKey = true;
        assertRefused("token", "main", c);
        IDP.alg = "ES256";
        assertRefused("token", "main", c);
        assertTrue(IDP.failures.isEmpty(), "令牌接口本身应当都通过(PKCE、client secret): " + IDP.failures);
    }

    @Test
    void ecKeysKeyRotationAndUserinfoFallback() {
        admin();
        String name = unique("ec");
        IDP.alg = "ES256";
        signedIn("main", claims("sub-" + name, name));
        IDP.alg = "RS256";
        IDP.rotate();
        signedIn("main", claims("sub-" + name, name));

        // ID Token 里只有 sub,用户名和组从 userinfo 读;userinfo 的 sub 对不上就拒绝
        String other = unique("ui");
        IDP.userinfo = claims("sub-" + other, other, "team-admins");
        Api user = signedIn("main", Map.of("sub", "sub-" + other));
        assertEquals(other, user.get("/api/v1/auth/me").json().get("username").asText());
        assertEquals("ADMIN", user.get("/api/v1/auth/me").json().get("orgRole").asText());
        assertRefused("token", "main", Map.of("sub", "sub-different"));
        IDP.userinfo = null;
        assertRefused("provider", "main", Map.of("sub", "sub-" + other));
        signedIn("main", claims("sub-" + other, other));
    }

    @Test
    void stateIsSingleUseBoundToTheBrowserAndReturnToStaysOnSite() {
        admin();
        String name = unique("st");
        Map<String, Object> c = claims("sub-" + name, name);
        Api browser = new Api(port);
        String callback = IDP.authorize(browser.get("/api/v1/auth/oidc/main/start").header("Location"), c);
        // 别的浏览器(没有绑定 Cookie,或绑定了自己的)拿到回调地址也登不进
        Api thief = new Api(port);
        assertEquals(PUBLIC_URL + "/login?ssoError=state", thief.get(callback).header("Location"));
        thief.get("/api/v1/auth/oidc/main/start");
        assertEquals(PUBLIC_URL + "/login?ssoError=state", thief.get(callback).header("Location"));
        assertEquals(PUBLIC_URL + "/login?ssoError=state", browser.get(callback.replace("/main/", "/strict/")).header("Location"));
        assertEquals(PUBLIC_URL + "/", browser.get(callback).header("Location"));
        assertEquals(PUBLIC_URL + "/login?ssoError=state", browser.get(callback).header("Location"), "只能用一次");

        Api denied = new Api(port);
        String state = MockOidc.form(java.net.URI.create(denied.get("/api/v1/auth/oidc/main/start").header("Location")).getRawQuery())
                .get("state");
        assertEquals(PUBLIC_URL + "/login?ssoError=provider",
                denied.get("/api/v1/auth/oidc/main/callback?error=access_denied&state=" + state).header("Location"));

        for (String evil : List.of("https://evil.invalid/x", "//evil.invalid", "/%5Cevil.invalid", "/api/v1/users")) {
            Api.Resp r = signIn(new Api(port), "main", c,
                    "?returnTo=" + java.net.URLEncoder.encode(evil.replace("%5C", "\\"), java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(PUBLIC_URL + "/", r.header("Location"), evil);
        }
    }
}
