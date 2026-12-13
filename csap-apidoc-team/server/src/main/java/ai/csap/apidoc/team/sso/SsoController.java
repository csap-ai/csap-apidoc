package ai.csap.apidoc.team.sso;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import ai.csap.apidoc.team.audit.AuditService;
import ai.csap.apidoc.team.auth.Actor;
import ai.csap.apidoc.team.auth.AuthFilter;
import ai.csap.apidoc.team.auth.LoginPolicy;
import ai.csap.apidoc.team.auth.RequestContext;
import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.config.TeamProperties;
import ai.csap.apidoc.team.user.UserService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** OIDC 授权码 + PKCE 登录(契约 team-1.6 §3)。这几个接口免登录。 */
@RestController
@RequestMapping("/api/v1/auth")
public class SsoController {

    private static final Logger log = LoggerFactory.getLogger(SsoController.class);
    private static final String BROWSER_COOKIE = "CSAP_TEAM_OIDC";
    private static final long CLOCK_SKEW_SECONDS = 60;

    private final OidcProviders providers;
    private final OidcClient client;
    private final OidcStates states;
    private final SsoAccounts accounts;
    private final AuthFilter filter;
    private final AuditService audit;
    private final UserService users;
    private final TeamProperties props;

    public SsoController(OidcProviders providers, OidcClient client, OidcStates states, SsoAccounts accounts,
                         AuthFilter filter, AuditService audit, UserService users, TeamProperties props) {
        this.providers = providers;
        this.client = client;
        this.states = states;
        this.accounts = accounts;
        this.filter = filter;
        this.audit = audit;
        this.users = users;
        this.props = props;
    }

    @GetMapping("/methods")
    public Map<String, Object> methods() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("localLogin", props.getAuth().isLocalLogin());
        List<Map<String, Object>> list = new ArrayList<>();
        for (TeamProperties.Provider p : providers.all()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", p.getId());
            x.put("name", p.getName() == null || p.getName().isBlank() ? p.getId() : p.getName());
            list.add(x);
        }
        m.put("providers", list);
        return m;
    }

    @GetMapping("/oidc/{id}/start")
    public ResponseEntity<Void> start(@PathVariable String id, @RequestParam(required = false) String returnTo,
                                      HttpServletRequest req, HttpServletResponse res) {
        TeamProperties.Provider p = require(id);
        String browser = browserCookie(req);
        if (browser == null) {
            browser = states.random();
        }
        String state = states.random();
        String nonce = states.random();
        String verifier = states.random();
        JsonNode meta;
        try {
            meta = client.metadata(p);
        } catch (OidcException e) {
            fail(p, null, e);
            return redirect(providers.publicUrl() + "/login?ssoError=" + e.code());
        }
        states.put(state, new OidcStates.Pending(id, browser, nonce, verifier, safeReturnTo(returnTo),
                System.currentTimeMillis() + OidcStates.TTL_MS));
        Map<String, String> q = new LinkedHashMap<>();
        q.put("response_type", "code");
        q.put("client_id", p.getClientId());
        q.put("redirect_uri", providers.redirectUri(p));
        q.put("scope", String.join(" ", p.getScopes()));
        q.put("state", state);
        q.put("nonce", nonce);
        q.put("code_challenge", challenge(verifier));
        q.put("code_challenge_method", "S256");
        res.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(BROWSER_COOKIE, browser).httpOnly(true).sameSite("Lax")
                .path("/").secure(req.isSecure() || providers.publicUrl().startsWith("https:"))
                .maxAge(OidcStates.TTL_MS / 1000).build().toString());
        String endpoint = meta.path("authorization_endpoint").asText();
        return redirect(endpoint + (endpoint.indexOf('?') < 0 ? "?" : "&") + OidcClient.query(q));
    }

    @GetMapping("/oidc/{id}/callback")
    public ResponseEntity<Void> callback(@PathVariable String id, @RequestParam(required = false) String code,
                                         @RequestParam(required = false) String state,
                                         @RequestParam(required = false) String error,
                                         HttpServletRequest req, HttpServletResponse res) {
        TeamProperties.Provider p = require(id);
        OidcStates.Pending pending = states.take(state, id, browserCookie(req));
        if (pending == null) {
            // 免登录请求随便就能构造出来,只记日志,不刷审计
            log.info("OIDC {} 回调的 state 无效或已用过", id);
            return redirect(providers.publicUrl() + "/login?ssoError=state");
        }
        String who = null;
        try {
            if (error != null || code == null) {
                throw new OidcException(OidcException.PROVIDER, "提供方返回错误: " + (error == null ? "缺少 code" : clip(error)));
            }
            JsonNode tokens = client.exchange(p, code, pending.verifier(), providers.redirectUri(p));
            SsoAccounts.Identity identity = identity(p, tokens, pending.nonce());
            who = identity.username();
            UserService.UserRow u = accounts.login(p, identity, RequestContext.ip());
            String method = LoginPolicy.OIDC_PREFIX + id;
            filter.startSsoSession(req, res, u, method);
            audit.logAs(Actor.user(u.id(), u.username(), "CONSOLE", RequestContext.ip()), "auth.login")
                    .reason("method=" + method).save();
            return redirect(providers.publicUrl() + pending.returnTo());
        } catch (OidcException e) {
            fail(p, who, e);
            return redirect(providers.publicUrl() + "/login?ssoError=" + e.code());
        }
    }

    private void fail(TeamProperties.Provider p, String who, OidcException e) {
        log.warn("OIDC {} 登录失败({}): {}", p.getId(), e.code(), e.getMessage());
        audit.logAs(new Actor(Actor.USER, null, who == null ? "sso" : clip(who), "CONSOLE", RequestContext.ip()), "auth.login.failed")
                .reason("method=" + LoginPolicy.OIDC_PREFIX + p.getId() + "; " + e.code() + ": " + e.getMessage()).save();
    }

    private TeamProperties.Provider require(String id) {
        TeamProperties.Provider p = providers.get(id);
        if (p == null) {
            throw ApiException.notFound("没有这个登录方式");
        }
        // 初始化之前不能走 SSO,否则先建出普通账号,初始化就再也做不了
        if (!users.initialized()) {
            throw ApiException.setupRequired();
        }
        return p;
    }

    /** 校验 ID Token,缺用户名或组时补读 userinfo。 */
    private SsoAccounts.Identity identity(TeamProperties.Provider p, JsonNode tokens, String nonce) {
        String idToken = tokens.path("id_token").asText("");
        JsonNode claims = JwtVerifier.verify(idToken, client.jwks(p, JwtVerifier.keyId(idToken)));
        check(OidcClient.trim(p.getIssuer()).equals(OidcClient.trim(claims.path("iss").asText(""))), "iss 不符");
        Set<String> aud = strings(claims.path("aud"));
        check(aud.contains(p.getClientId()), "aud 不含本应用");
        String azp = claims.path("azp").asText("");
        check(azp.isEmpty() ? aud.size() == 1 : azp.equals(p.getClientId()), "azp 不符");
        check(claims.path("exp").asLong(0) > System.currentTimeMillis() / 1000 - CLOCK_SKEW_SECONDS, "已过期");
        check(nonce.equals(claims.path("nonce").asText("")), "nonce 不符");
        String sub = claims.path("sub").asText("");
        check(!sub.isEmpty() && sub.length() <= 255, "sub 无效");

        boolean needsGroups = !p.getMappings().isEmpty() || !p.getAllowedGroups().isEmpty() || !p.getAdminGroups().isEmpty();
        JsonNode info = null;
        if (!claims.hasNonNull(p.getUsernameClaim()) || (needsGroups && !claims.has(p.getGroupsClaim()))) {
            info = client.userinfo(p, tokens.path("access_token").asText(""));
            if (info != null && !sub.equals(info.path("sub").asText(""))) {
                throw new OidcException(OidcException.TOKEN, "userinfo 的 sub 与 ID Token 不一致");
            }
        }
        String username = claim(claims, info, p.getUsernameClaim()).asText("");
        if (username.isEmpty()) {
            username = claim(claims, info, "email").asText(sub);
        }
        return new SsoAccounts.Identity(sub, username, claim(claims, info, p.getDisplayNameClaim()).asText(""),
                strings(claim(claims, info, p.getGroupsClaim())));
    }

    private static JsonNode claim(JsonNode claims, JsonNode info, String name) {
        return claims.hasNonNull(name) || info == null ? claims.path(name) : info.path(name);
    }

    /** 字符串或字符串数组。 */
    private static Set<String> strings(JsonNode n) {
        Set<String> out = new LinkedHashSet<>();
        if (n.isTextual()) {
            out.add(n.asText());
        } else {
            n.forEach(x -> out.add(x.asText()));
        }
        return out;
    }

    private static void check(boolean ok, String detail) {
        if (!ok) {
            throw new OidcException(OidcException.TOKEN, "ID Token " + detail);
        }
    }

    /** 只接受站内路径,防止登录后被带到别的网站。 */
    static String safeReturnTo(String path) {
        if (path == null || !path.startsWith("/") || path.startsWith("//") || path.startsWith("/api/") || path.length() > 1000
                || path.chars().anyMatch(c -> c < 0x20 || c == '\\' || c == 0x7f)) {
            return "/";
        }
        try {
            return new URI(path).toASCIIString();
        } catch (java.net.URISyntaxException e) {
            return "/";
        }
    }

    private static String browserCookie(HttpServletRequest req) {
        if (req.getCookies() != null) {
            for (Cookie c : req.getCookies()) {
                if (BROWSER_COOKIE.equals(c.getName()) && c.getValue().matches("[A-Za-z0-9_-]{43}")) {
                    return c.getValue();
                }
            }
        }
        return null;
    }

    private static String challenge(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ResponseEntity<Void> redirect(String url) {
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, url)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }

    private static String clip(String s) {
        return s.length() > 100 ? s.substring(0, 100) : s;
    }
}
