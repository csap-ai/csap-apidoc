package ai.csap.apidoc.team.support;

import java.math.BigInteger;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 测试专用 OIDC 提供方:discovery / token / jwks / userinfo,校验 client secret 和 PKCE。
 * 授权页由测试代替:{@link #authorize} 按授权地址发一个 code。密钥和 secret 都是每次现生成的。
 */
public class MockOidc {

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    public final LocalHttp http = new LocalHttp();
    public final String clientId = "csap-team";
    public final String clientSecret = UUID.randomUUID().toString();
    /** RS256 / ES256 / none / HS256(后两种应被拒绝) */
    public volatile String alg = "RS256";
    /** 改写即将签名的声明,造坏令牌用 */
    public volatile UnaryOperator<Map<String, Object>> tamper = c -> c;
    public volatile Map<String, Object> userinfo;
    private volatile String kid = "k1";
    private volatile KeyPair rsa = generate("RSA");
    private final KeyPair ec = generate("EC");
    /** 用另一把没公开的私钥签名 */
    public volatile boolean wrongKey;

    private record Grant(String challenge, String nonce, String redirectUri, Map<String, Object> claims) {
    }

    private final Map<String, Grant> codes = new ConcurrentHashMap<>();
    public final List<String> failures = new ArrayList<>();

    public MockOidc() {
        http.handler = this::handle;
    }

    public String issuer() {
        return http.url();
    }

    /** 轮换 RSA 签名密钥,kid 变化。 */
    public void rotate() {
        rsa = generate("RSA");
        kid = "k" + UUID.randomUUID();
    }

    public void reset() {
        alg = "RS256";
        tamper = c -> c;
        userinfo = null;
        wrongKey = false;
    }

    /** 用户在提供方登录成功:返回回调路径(含 code 和 state)。 */
    public String authorize(String authorizationUrl, Map<String, Object> claims) {
        Map<String, String> q = form(URI.create(authorizationUrl).getRawQuery());
        String code = UUID.randomUUID().toString();
        codes.put(code, new Grant(q.get("code_challenge"), q.get("nonce"), q.get("redirect_uri"), claims));
        return URI.create(q.get("redirect_uri")).getPath() + "?code=" + code + "&state="
                + URLEncoder.encode(q.get("state"), StandardCharsets.UTF_8);
    }

    private LocalHttp.Res handle(LocalHttp.Req req) {
        String base = http.url();
        return switch (req.path()) {
            case "/.well-known/openid-configuration" -> json(Map.of("issuer", base, "authorization_endpoint", base + "/authorize",
                    "token_endpoint", base + "/token", "jwks_uri", base + "/jwks", "userinfo_endpoint", base + "/userinfo",
                    "end_session_endpoint", base + "/logout"));
            case "/jwks" -> json(Map.of("keys", List.of(rsaJwk(), ecJwk())));
            case "/userinfo" -> userinfo == null ? new LocalHttp.Res(404, "{}") : json(userinfo);
            case "/token" -> token(req);
            default -> new LocalHttp.Res(404, "{}");
        };
    }

    private LocalHttp.Res token(LocalHttp.Req req) {
        Map<String, String> f = form(req.body());
        String basic = "Basic " + Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        Grant g = codes.remove(f.getOrDefault("code", ""));
        String problem = !basic.equals(req.header("Authorization")) ? "invalid_client"
                : g == null ? "invalid_grant"
                : !g.redirectUri().equals(f.get("redirect_uri")) ? "redirect_uri"
                : !g.challenge().equals(B64.encodeToString(sha256(f.getOrDefault("code_verifier", "")))) ? "pkce"
                : null;
        if (problem != null) {
            failures.add(problem);
            return new LocalHttp.Res(400, "{\"error\":\"" + problem + "\"}");
        }
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", http.url());
        claims.put("aud", clientId);
        claims.put("exp", System.currentTimeMillis() / 1000 + 300);
        claims.put("nonce", g.nonce());
        claims.putAll(g.claims());
        return json(Map.of("access_token", "at", "token_type", "Bearer", "id_token", sign(tamper.apply(claims))));
    }

    private String sign(Map<String, Object> claims) {
        String kidOfAlg = alg.startsWith("ES") ? "ec" : kid;
        String input = B64.encodeToString(Api.write(Map.of("alg", alg, "kid", kidOfAlg)).getBytes(StandardCharsets.UTF_8)) + "."
                + B64.encodeToString(Api.write(claims).getBytes(StandardCharsets.UTF_8));
        try {
            byte[] sig;
            if ("none".equals(alg)) {
                sig = new byte[0];
            } else if ("HS256".equals(alg)) {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(clientSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                sig = mac.doFinal(input.getBytes(StandardCharsets.US_ASCII));
            } else {
                boolean es = alg.startsWith("ES");
                Signature s = Signature.getInstance(es ? "SHA256withECDSAinP1363Format" : "SHA256withRSA");
                s.initSign(wrongKey ? generate(es ? "EC" : "RSA").getPrivate() : es ? ec.getPrivate() : rsa.getPrivate());
                s.update(input.getBytes(StandardCharsets.US_ASCII));
                sig = s.sign();
            }
            return input + "." + B64.encodeToString(sig);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> rsaJwk() {
        RSAPublicKey k = (RSAPublicKey) rsa.getPublic();
        return Map.of("kty", "RSA", "use", "sig", "kid", kid, "n", number(k.getModulus()), "e", number(k.getPublicExponent()));
    }

    private Map<String, Object> ecJwk() {
        ECPublicKey k = (ECPublicKey) ec.getPublic();
        return Map.of("kty", "EC", "use", "sig", "kid", "ec", "crv", "P-256", "x", number(k.getW().getAffineX()),
                "y", number(k.getW().getAffineY()));
    }

    private static String number(BigInteger n) {
        byte[] b = n.toByteArray();
        if (b.length > 1 && b[0] == 0) {
            b = java.util.Arrays.copyOfRange(b, 1, b.length);
        }
        return B64.encodeToString(b);
    }

    private static KeyPair generate(String type) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance(type);
            if ("EC".equals(type)) {
                g.initialize(new ECGenParameterSpec("secp256r1"));
            } else {
                g.initialize(2048);
            }
            return g.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Map<String, String> form(String s) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : (s == null ? "" : s).split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) {
                out.put(pair.substring(0, i), URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static LocalHttp.Res json(Object o) {
        return new LocalHttp.Res(200, Api.write(o));
    }
}
