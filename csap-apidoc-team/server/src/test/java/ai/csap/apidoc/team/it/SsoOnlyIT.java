package ai.csap.apidoc.team.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import ai.csap.apidoc.team.support.AbstractIT;
import ai.csap.apidoc.team.support.Api;

/** 关闭本地密码登录,只留应急账号(契约 team-1.6 §3.4)。 */
class SsoOnlyIT extends AbstractIT {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> "jdbc:h2:mem:ssoonly;DB_CLOSE_DELAY=-1");
        r.add("spring.datasource.username", () -> "sa");
        r.add("spring.datasource.password", () -> "");
        r.add("csap.team.auth.local-login", () -> "false");
        r.add("csap.team.auth.emergency-admins", () -> "admin");
    }

    @Test
    void onlyListedAdminsMayUseAPassword() {
        Api admin = admin();
        assertFalse(new Api(port).get("/api/v1/auth/methods").json().get("localLogin").asBoolean());
        for (String orgRole : new String[] {"MEMBER", "ADMIN"}) {
            String name = unique("local");
            assertEquals(200, admin.post("/api/v1/users",
                    Map.of("username", name, "displayName", name, "password", "Passw0rd!!", "orgRole", orgRole)).status());
            Api other = new Api(port);
            Api.Resp r = other.post("/api/v1/auth/login", Map.of("username", name, "password", "Passw0rd!!"));
            assertEquals(403, r.status(), r.text());
            assertEquals(401, other.get("/api/v1/auth/me").status());
            // 密码不对时看不出本地登录是否对这个账号开放
            assertEquals(401, other.post("/api/v1/auth/login", Map.of("username", name, "password", "wrong-pass")).status());
        }
        assertEquals("password", admin.get("/api/v1/auth/me").json().get("loginMethod").asText());
        assertEquals("method=password; 本地登录已关闭",
                auditList(admin, "action=auth.login.failed").get("items").get(1).get("reason").asText());
    }
}
