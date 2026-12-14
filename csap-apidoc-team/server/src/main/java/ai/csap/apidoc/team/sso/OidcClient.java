package ai.csap.apidoc.team.sso;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import ai.csap.apidoc.team.common.Json;
import ai.csap.apidoc.team.config.TeamProperties;
import com.fasterxml.jackson.databind.JsonNode;

/** 和提供方通信:discovery、换令牌、JWKS、userinfo。 */
@Component
public class OidcClient {

    private static final long DISCOVERY_TTL_MS = 600_000L;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    private record Cached(JsonNode value, long at) {
    }

    private final Map<String, Cached> metadata = new ConcurrentHashMap<>();
    private final Map<String, JsonNode> keys = new ConcurrentHashMap<>();

    public JsonNode metadata(TeamProperties.Provider p) {
        long now = System.currentTimeMillis();
        Cached c = metadata.get(p.getId());
        if (c != null && now - c.at() < DISCOVERY_TTL_MS) {
            return c.value();
        }
        String issuer = trim(p.getIssuer());
        JsonNode doc = json(HttpRequest.newBuilder(uri(issuer + "/.well-known/openid-configuration")).GET(), "discovery");
        if (!issuer.equals(trim(doc.path("issuer").asText("")))) {
            throw new OidcException(OidcException.PROVIDER, "discovery 里的 issuer 与配置不一致: " + doc.path("issuer").asText(""));
        }
        for (String field : new String[] {"authorization_endpoint", "token_endpoint", "jwks_uri"}) {
            if (!doc.path(field).asText("").startsWith("http")) {
                throw new OidcException(OidcException.PROVIDER, "discovery 缺少 " + field);
            }
        }
        metadata.put(p.getId(), new Cached(doc, now));
        return doc;
    }

    /** 授权码换令牌。 */
    public JsonNode exchange(TeamProperties.Provider p, String code, String verifier, String redirectUri) {
        JsonNode meta = metadata(p);
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", redirectUri);
        form.put("code_verifier", verifier);
        HttpRequest.Builder req = HttpRequest.newBuilder(uri(meta.path("token_endpoint").asText()))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json");
        String secret = p.getClientSecret();
        if (secret == null || secret.isEmpty()) {
            form.put("client_id", p.getClientId());
        } else if (basicAuth(meta)) {
            String raw = encode(p.getClientId()) + ":" + encode(secret);
            req.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8)));
        } else {
            form.put("client_id", p.getClientId());
            form.put("client_secret", secret);
        }
        return json(req.POST(HttpRequest.BodyPublishers.ofString(query(form))), "token");
    }

    /** 缓存的 JWKS;里面没有需要的 kid 时重新拉一次(提供方轮换了密钥)。 */
    public JsonNode jwks(TeamProperties.Provider p, String kid) {
        JsonNode cached = keys.get(p.getId());
        if (cached != null && JwtVerifier.hasKey(cached, kid)) {
            return cached;
        }
        JsonNode fresh = json(HttpRequest.newBuilder(uri(metadata(p).path("jwks_uri").asText())).GET(), "jwks");
        keys.put(p.getId(), fresh);
        return fresh;
    }

    /** 没有 userinfo 端点返回 null。 */
    public JsonNode userinfo(TeamProperties.Provider p, String accessToken) {
        String url = metadata(p).path("userinfo_endpoint").asText("");
        if (url.isEmpty() || accessToken.isEmpty()) {
            return null;
        }
        return json(HttpRequest.newBuilder(uri(url)).header("Authorization", "Bearer " + accessToken)
                .header("Accept", "application/json").GET(), "userinfo");
    }

    private static boolean basicAuth(JsonNode meta) {
        JsonNode methods = meta.path("token_endpoint_auth_methods_supported");
        if (!methods.isArray()) {
            return true;
        }
        for (JsonNode m : methods) {
            if ("client_secret_basic".equals(m.asText())) {
                return true;
            }
        }
        return false;
    }

    private JsonNode json(HttpRequest.Builder req, String what) {
        try {
            HttpResponse<String> res = http.send(req.timeout(TIMEOUT).build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                // 只记 OAuth 的 error 字段,响应原文可能带敏感内容
                String error = "";
                try {
                    error = Json.read(res.body()).path("error").asText("");
                } catch (RuntimeException ignored) {
                    // 不是 JSON
                }
                throw new OidcException(OidcException.PROVIDER, what + " 返回 " + res.statusCode() + " " + error);
            }
            JsonNode n = Json.read(res.body());
            if (n == null || !n.isObject()) {
                throw new OidcException(OidcException.PROVIDER, what + " 返回的不是 JSON 对象");
            }
            return n;
        } catch (IOException | IllegalArgumentException e) {
            throw new OidcException(OidcException.PROVIDER, what + " 请求失败: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OidcException(OidcException.PROVIDER, what + " 请求被中断");
        }
    }

    private static URI uri(String url) {
        try {
            return URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new OidcException(OidcException.PROVIDER, "地址无效: " + url);
        }
    }

    static String trim(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static String query(Map<String, String> params) {
        return params.entrySet().stream().map(e -> e.getKey() + "=" + encode(e.getValue())).collect(Collectors.joining("&"));
    }
}
