package ai.csap.apidoc.team.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

import ai.csap.apidoc.team.support.AbstractIT;
import ai.csap.apidoc.team.support.Api;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 对着真实的 Keycloak 走一遍授权码 + PKCE。默认跳过(要拉镜像),手工跑:
 * <pre>mvn test -DskipTests=false -Dcsap.keycloak.it=true -Dtest=KeycloakSsoIT</pre>
 * realm、账号和密钥都在运行时生成,容器用完即删。
 */
@EnabledIfSystemProperty(named = "csap.keycloak.it", matches = "true")
class KeycloakSsoIT extends AbstractIT {

    static final String IMAGE = "quay.io/keycloak/keycloak:26.8";
    static final String PUBLIC_URL = "http://team.test";
    static final String SECRET = UUID.randomUUID().toString();
    static final String PASSWORD = "Kc-" + UUID.randomUUID();
    static GenericContainer<?> keycloak;

    private static synchronized String issuer() {
        if (keycloak == null) {
            keycloak = new GenericContainer<>(IMAGE).withExposedPorts(8080)
                    .withCopyToContainer(Transferable.of(realm()), "/opt/keycloak/data/import/acme-realm.json")
                    .withCommand("start-dev", "--import-realm")
                    .waitingFor(Wait.forHttp("/realms/acme/.well-known/openid-configuration").forPort(8080)
                            .withStartupTimeout(Duration.ofMinutes(5)));
            keycloak.start();
        }
        return "http://localhost:" + keycloak.getMappedPort(8080) + "/realms/acme";
    }

    private static String realm() {
        Map<String, Object> mapper = Map.of("name", "groups", "protocol", "openid-connect",
                "protocolMapper", "oidc-group-membership-mapper", "config", Map.of("claim.name", "groups", "full.path", "false",
                        "id.token.claim", "true", "access.token.claim", "true", "userinfo.token.claim", "true"));
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("clientId", "csap-team");
        client.put("secret", SECRET);
        client.put("publicClient", false);
        client.put("standardFlowEnabled", true);
        client.put("directAccessGrantsEnabled", false);
        client.put("redirectUris", List.of(PUBLIC_URL + "/api/v1/auth/oidc/kc/callback"));
        client.put("attributes", Map.of("pkce.code.challenge.method", "S256",
                "post.logout.redirect.uris", PUBLIC_URL + "/login"));
        client.put("protocolMappers", List.of(mapper));
        return Api.write(Map.of("realm", "acme", "enabled", true, "sslRequired", "none",
                "groups", List.of(Map.of("name", "order-dev"), Map.of("name", "apidoc-admins")),
                "clients", List.of(client),
                "users", List.of(user("dev1", "/order-dev"), user("boss1", "/apidoc-admins"))));
    }

    private static Map<String, Object> user(String name, String group) {
        return Map.of("username", name, "enabled", true, "firstName", name, "lastName", "Test",
                "email", name + "@example.test", "emailVerified", true, "groups", List.of(group),
                "credentials", List.of(Map.of("type", "password", "value", PASSWORD, "temporary", false)));
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> "jdbc:h2:mem:keycloak;DB_CLOSE_DELAY=-1");
        r.add("spring.datasource.username", () -> "sa");
        r.add("spring.datasource.password", () -> "");
        r.add("csap.team.public-url", () -> PUBLIC_URL);
        String p = "csap.team.auth.oidc.providers[0].";
        r.add(p + "id", () -> "kc");
        r.add(p + "issuer", KeycloakSsoIT::issuer);
        r.add(p + "client-id", () -> "csap-team");
        r.add(p + "client-secret", () -> SECRET);
        r.add(p + "admin-groups", () -> "apidoc-admins");
        r.add(p + "mappings[0].group", () -> "order-dev");
        r.add(p + "mappings[0].project", () -> "KC订单");
        r.add(p + "mappings[0].role", () -> "DEVELOPER");
    }

    /** 浏览器在 Keycloak 一侧:Keycloak 的 Cookie 带 Secure,JDK 的 CookieManager 不会在 http 上回传,手工带。 */
    private static final class Browser {
        private final HttpClient http = HttpClient.newHttpClient();
        private final Map<String, String> cookies = new LinkedHashMap<>();

        HttpResponse<String> send(String url, String form) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30));
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                b.header("Cookie", String.join("; ", pairs));
            }
            if (form != null) {
                b.header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form));
            }
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            for (String c : r.headers().allValues("set-cookie")) {
                String pair = c.split(";", 2)[0];
                int i = pair.indexOf('=');
                cookies.put(pair.substring(0, i), pair.substring(i + 1));
            }
            return r;
        }
    }

    /** 在 Keycloak 登录页提交账号密码,返回团队版回调的响应。 */
    private Api.Resp signIn(Api console, Browser idp, String username) throws Exception {
        Api.Resp start = console.get("/api/v1/auth/oidc/kc/start?returnTo=%2Fdocs");
        assertEquals(302, start.status(), start.text());
        HttpResponse<String> page = idp.send(start.header("Location"), null);
        assertEquals(200, page.statusCode(), page.body());
        Matcher action = Pattern.compile("id=\"kc-form-login\"[^>]*action=\"([^\"]+)\"|action=\"([^\"]+login-actions/authenticate[^\"]+)\"")
                .matcher(page.body());
        assertTrue(action.find(), "登录页里没有表单");
        String url = (action.group(1) != null ? action.group(1) : action.group(2)).replace("&amp;", "&");
        HttpResponse<String> posted = idp.send(url, "username=" + username + "&password="
                + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8) + "&credentialId=");
        assertEquals(302, posted.statusCode(), posted.body());
        URI callback = URI.create(posted.headers().firstValue("location").orElseThrow());
        assertEquals("team.test", callback.getHost(), callback.toString());
        return console.get(callback.getRawPath() + "?" + callback.getRawQuery());
    }

    @Test
    void authorizationCodeFlowGroupMappingAndLogout() throws Exception {
        Api admin = admin();
        assertEquals(200, admin.post("/api/v1/projects", Map.of("name", "KC订单")).status());

        Api dev = new Api(port);
        Browser idp = new Browser();
        Api.Resp done = signIn(dev, idp, "dev1");
        assertEquals(PUBLIC_URL + "/docs", done.header("Location"), auditList(admin, "action=auth.login.failed").toString());
        JsonNode me = dev.get("/api/v1/auth/me").json();
        assertEquals("dev1", me.get("username").asText());
        assertEquals("dev1 Test", me.get("displayName").asText());
        assertEquals("oidc:kc", me.get("loginMethod").asText());
        assertEquals("MEMBER", me.get("orgRole").asText());
        assertEquals("DEVELOPER", me.get("projects").get(0).get("role").asText());
        assertFalse(me.get("hasPassword").asBoolean());

        String logout = dev.post("/api/v1/auth/logout", null).json().get("logoutUrl").asText();
        assertEquals(401, dev.get("/api/v1/auth/me").status());
        HttpResponse<String> confirm = idp.send(logout, null);
        assertEquals(200, confirm.statusCode(), "Keycloak 应接受登出地址和返回地址: " + confirm.body());

        Api boss = new Api(port);
        assertEquals(PUBLIC_URL + "/docs", signIn(boss, new Browser(), "boss1").header("Location"));
        assertEquals("ADMIN", boss.get("/api/v1/auth/me").json().get("orgRole").asText());
    }
}
