package ai.csap.apidoc.team.auth;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import ai.csap.apidoc.team.audit.AuditService;
import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.config.TeamProperties;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.db.Settings;
import ai.csap.apidoc.team.sso.OidcClient;
import ai.csap.apidoc.team.sso.OidcException;
import ai.csap.apidoc.team.sso.OidcProviders;
import ai.csap.apidoc.team.user.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 初始化、登录、当前用户、改密码。 */
@RestController
@RequestMapping("/api/v1")
public class AuthController {

    private final UserService users;
    private final PasswordService passwords;
    private final SessionTokens sessions;
    private final LoginGuard guard;
    private final AuthFilter filter;
    private final AuditService audit;
    private final Settings settings;
    private final Access access;
    private final Db db;
    private final LoginPolicy policy;
    private final OidcProviders providers;
    private final OidcClient oidc;

    public AuthController(UserService users, PasswordService passwords, SessionTokens sessions, LoginGuard guard,
                          AuthFilter filter, AuditService audit, Settings settings, Access access, Db db, LoginPolicy policy,
                          OidcProviders providers, OidcClient oidc) {
        this.users = users;
        this.passwords = passwords;
        this.sessions = sessions;
        this.guard = guard;
        this.filter = filter;
        this.audit = audit;
        this.settings = settings;
        this.access = access;
        this.db = db;
        this.policy = policy;
        this.providers = providers;
        this.oidc = oidc;
    }

    @GetMapping("/setup/status")
    public Map<String, Object> setupStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("initialized", users.initialized());
        return m;
    }

    @PostMapping("/setup")
    public Map<String, Object> setup(@RequestBody Map<String, Object> body, HttpServletRequest req, HttpServletResponse res) {
        synchronized (this) {
            if (users.initialized()) {
                throw ApiException.conflict("系统已经初始化");
            }
            String org = str(body, "orgName");
            if (org == null || org.isBlank() || org.length() > 128) {
                throw ApiException.validation("组织名称不能为空且不超过 128 字");
            }
            UserService.UserRow u = users.create(str(body, "username"), str(body, "displayName"), str(body, "password"), "ADMIN");
            settings.set("org.name", org.trim());
            RequestContext.setActor(Actor.user(u.id(), u.username(), "CONSOLE", RequestContext.ip()));
            audit.log("setup.init").reason("组织 " + org.trim()).save();
            startSession(req, res, u);
            return meInfo(u, LoginPolicy.PASSWORD);
        }
    }

    @PostMapping("/auth/login")
    public Map<String, Object> login(@RequestBody Map<String, Object> body, HttpServletRequest req, HttpServletResponse res) {
        String username = str(body, "username");
        String password = str(body, "password");
        long now = System.currentTimeMillis();
        String ip = RequestContext.ip();
        if (username == null || password == null) {
            throw ApiException.validation("用户名和密码不能为空");
        }
        Actor anon = new Actor(Actor.USER, null, username.length() > 128 ? username.substring(0, 128) : username, "CONSOLE", ip);
        if (guard.isLocked(username, ip, now)) {
            audit.logAs(anon, "auth.login.failed").reason("method=password; 账号已锁定").save();
            throw ApiException.locked("登录失败次数过多,账号已锁定 15 分钟");
        }
        UserService.UserRow u = users.byUsername(username);
        // 用户不存在时也做一次哈希比较,避免通过耗时枚举用户名
        boolean ok = u != null && "ACTIVE".equals(u.status()) && passwords.matches(password, u.passwordHash());
        if (u == null) {
            passwords.burn(password);
        }
        if (!ok) {
            guard.fail(username, ip, now);
            audit.logAs(anon, "auth.login.failed").reason("method=password; "
                    + (u != null && !"ACTIVE".equals(u.status()) ? "账号已停用" : "用户名或密码错误")).save();
            throw ApiException.unauthorized("用户名或密码错误");
        }
        guard.success(username, ip);
        // 密码对了再判断,猜不中密码的人看不出账号是否存在
        if (!policy.passwordAllowed(u.username(), "ADMIN".equals(u.orgRole()))) {
            audit.logAs(anon, "auth.login.failed").reason("method=password; 本地登录已关闭").save();
            throw ApiException.forbidden("本地密码登录已关闭,请使用单点登录");
        }
        startSession(req, res, u);
        audit.logAs(Actor.user(u.id(), u.username(), "CONSOLE", ip), "auth.login").reason("method=password").save();
        return meInfo(u, LoginPolicy.PASSWORD);
    }

    @PostMapping("/auth/logout")
    public Map<String, Object> logout(HttpServletRequest req, HttpServletResponse res) {
        String method = loginMethod(req);
        audit.log("auth.logout").reason("method=" + method).save();
        filter.clearSessionCookie(req, res);
        Map<String, Object> out = new LinkedHashMap<>();
        String url = providerLogoutUrl(method);
        if (url != null) {
            out.put("logoutUrl", url);
        }
        return out;
    }

    @GetMapping("/auth/me")
    public Map<String, Object> me(HttpServletRequest req) {
        SessionUser s = access.user();
        return meInfo(users.byId(s.id()), loginMethod(req));
    }

    @PostMapping("/auth/password")
    public Map<String, Object> password(@RequestBody Map<String, Object> body, HttpServletRequest req, HttpServletResponse res) {
        SessionUser s = access.user();
        UserService.UserRow u = users.byId(s.id());
        if (!passwords.matches(str(body, "oldPassword"), u.passwordHash())) {
            throw ApiException.validation("原密码不正确");
        }
        String np = str(body, "newPassword");
        passwords.validate(np);
        String hash = passwords.hash(np);
        users.setPassword(u.id(), hash);
        audit.log("auth.password").save();
        long now = System.currentTimeMillis();
        // SSO 账号进不到这里(没有可匹配的原密码);管理员给它设过密码后按密码会话处理
        filter.addSessionCookie(req, res, sessions.issue(u.id(), passwords.fingerprint(hash), now, filter.ttlMs()));
        return new LinkedHashMap<>();
    }

    private void startSession(HttpServletRequest req, HttpServletResponse res, UserService.UserRow u) {
        long now = System.currentTimeMillis();
        filter.addSessionCookie(req, res, sessions.issue(u.id(), passwords.fingerprint(u.passwordHash()), now, filter.ttlMs()));
    }

    private static String loginMethod(HttpServletRequest req) {
        Object m = req.getAttribute(AuthFilter.LOGIN_METHOD);
        return m == null ? LoginPolicy.PASSWORD : (String) m;
    }

    /** 提供方支持 RP 发起登出时返回跳转地址;提供方不可达不影响本地登出。 */
    private String providerLogoutUrl(String method) {
        if (!method.startsWith(LoginPolicy.OIDC_PREFIX)) {
            return null;
        }
        TeamProperties.Provider p = providers.get(method.substring(LoginPolicy.OIDC_PREFIX.length()));
        if (p == null) {
            return null;
        }
        try {
            String end = oidc.metadata(p).path("end_session_endpoint").asText("");
            if (end.isEmpty()) {
                return null;
            }
            return end + (end.indexOf('?') < 0 ? "?" : "&") + "client_id=" + URLEncoder.encode(p.getClientId(), StandardCharsets.UTF_8)
                    + "&post_logout_redirect_uri=" + URLEncoder.encode(providers.publicUrl() + "/login", StandardCharsets.UTF_8);
        } catch (OidcException e) {
            return null;
        }
    }

    private Map<String, Object> meInfo(UserService.UserRow u, String method) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id());
        m.put("username", u.username());
        m.put("displayName", u.displayName());
        m.put("orgRole", u.orgRole());
        m.put("loginMethod", method);
        m.put("hasPassword", u.passwordHash().startsWith("$2"));
        List<Map<String, Object>> projects = new ArrayList<>();
        if ("ADMIN".equals(u.orgRole())) {
            for (Object[] r : db.query("SELECT p.id, p.name, m.role FROM csap_team_project p LEFT JOIN csap_team_member m"
                    + " ON m.project_id = p.id AND m.user_id = ? ORDER BY p.id",
                    (rs, i) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getString(3)}, u.id())) {
                projects.add(project(r[0], r[1], r[2] == null ? "MAINTAINER" : r[2]));
            }
        } else {
            for (Object[] r : db.query("SELECT p.id, p.name, m.role FROM csap_team_member m JOIN csap_team_project p"
                    + " ON p.id = m.project_id WHERE m.user_id = ? ORDER BY p.id",
                    (rs, i) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getString(3)}, u.id())) {
                projects.add(project(r[0], r[1], r[2]));
            }
        }
        // 服务级覆盖可能让本人在个别服务上高于项目角色,前端据此决定是否给出"新建修改单"等入口
        for (Object[] r : db.query("SELECT s.project_id, r.role FROM csap_team_service_role r JOIN csap_team_project_service s"
                        + " ON s.service = r.service WHERE r.user_id = ?",
                (rs, i) -> new Object[] {rs.getLong(1), rs.getString(2)}, u.id())) {
            Role override = Role.parse((String) r[1]);
            for (Map<String, Object> p : projects) {
                Role current = Role.parse((String) p.get("maxServiceRole"));
                if (override != null && current != null && r[0].equals(p.get("id")) && override.atLeast(current)) {
                    p.put("maxServiceRole", override.name());
                }
            }
        }
        m.put("projects", projects);
        return m;
    }

    private static Map<String, Object> project(Object id, Object name, Object role) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", id);
        p.put("name", name);
        p.put("role", role);
        p.put("maxServiceRole", role);
        return p;
    }

    static String str(Map<String, Object> body, String k) {
        Object v = body.get(k);
        return v instanceof String s ? s : null;
    }
}
