package ai.csap.apidoc.team.sso;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import ai.csap.apidoc.team.common.Json;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * ID Token 签名校验(JWKS),只用 JDK。只接受非对称算法 RS256/384/512、ES256/384/512:
 * {@code none} 和 HS* 一律拒绝,避免算法混淆。声明(iss/aud/exp/nonce)由调用方校验。
 */
final class JwtVerifier {

    private record Alg(String kty, String jca, String curve) {
    }

    private static final Map<String, Alg> ALGS = Map.of(
            "RS256", new Alg("RSA", "SHA256withRSA", null),
            "RS384", new Alg("RSA", "SHA384withRSA", null),
            "RS512", new Alg("RSA", "SHA512withRSA", null),
            "ES256", new Alg("EC", "SHA256withECDSAinP1363Format", "P-256"),
            "ES384", new Alg("EC", "SHA384withECDSAinP1363Format", "P-384"),
            "ES512", new Alg("EC", "SHA512withECDSAinP1363Format", "P-521"));

    private static final Map<String, String> CURVES = Map.of("P-256", "secp256r1", "P-384", "secp384r1", "P-521", "secp521r1");

    private JwtVerifier() {
    }

    /** 头里的 kid;可为 null。 */
    static String keyId(String token) {
        JsonNode header = part(split(token)[0]);
        return header.hasNonNull("kid") ? header.get("kid").asText() : null;
    }

    /** 验签通过返回声明;否则抛 {@link OidcException}。 */
    static JsonNode verify(String token, JsonNode jwks) {
        String[] p = split(token);
        JsonNode header = part(p[0]);
        Alg alg = ALGS.get(header.path("alg").asText(""));
        if (alg == null) {
            throw invalid("不接受的签名算法 " + header.path("alg").asText(""));
        }
        String kid = header.hasNonNull("kid") ? header.get("kid").asText() : null;
        byte[] signed = (p[0] + "." + p[1]).getBytes(StandardCharsets.US_ASCII);
        byte[] signature = decode(p[2]);
        for (JsonNode jwk : candidates(jwks, alg, kid)) {
            try {
                Signature s = Signature.getInstance(alg.jca());
                s.initVerify(publicKey(jwk, alg));
                s.update(signed);
                if (s.verify(signature)) {
                    return part(p[1]);
                }
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                // 这把密钥不可用,试下一把
            }
        }
        throw invalid("签名校验失败");
    }

    static boolean hasKey(JsonNode jwks, String kid) {
        for (JsonNode k : jwks.path("keys")) {
            if (kid == null || kid.equals(k.path("kid").asText(null))) {
                return true;
            }
        }
        return false;
    }

    private static List<JsonNode> candidates(JsonNode jwks, Alg alg, String kid) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode k : jwks.path("keys")) {
            if (alg.kty().equals(k.path("kty").asText())
                    && !"enc".equals(k.path("use").asText())
                    && (kid == null || kid.equals(k.path("kid").asText(null)))
                    && (alg.curve() == null || alg.curve().equals(k.path("crv").asText()))) {
                out.add(k);
            }
        }
        return out;
    }

    private static PublicKey publicKey(JsonNode jwk, Alg alg) throws GeneralSecurityException {
        if ("RSA".equals(alg.kty())) {
            return KeyFactory.getInstance("RSA").generatePublic(
                    new RSAPublicKeySpec(number(jwk, "n"), number(jwk, "e")));
        }
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec(CURVES.get(alg.curve())));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(
                new ECPoint(number(jwk, "x"), number(jwk, "y")), params.getParameterSpec(ECParameterSpec.class)));
    }

    private static BigInteger number(JsonNode jwk, String field) {
        return new BigInteger(1, decode(jwk.path(field).asText("")));
    }

    private static String[] split(String token) {
        String[] p = token == null ? new String[0] : token.split("\\.");
        if (p.length != 3) {
            throw invalid("不是 JWS 紧凑格式");
        }
        return p;
    }

    private static JsonNode part(String base64) {
        try {
            JsonNode n = Json.read(new String(decode(base64), StandardCharsets.UTF_8));
            if (n == null || !n.isObject()) {
                throw invalid("内容不是 JSON 对象");
            }
            return n;
        } catch (IllegalArgumentException e) {
            throw invalid("内容无法解析");
        }
    }

    private static byte[] decode(String s) {
        try {
            return Base64.getUrlDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            throw invalid("base64 无效");
        }
    }

    private static OidcException invalid(String detail) {
        return new OidcException(OidcException.TOKEN, "ID Token " + detail);
    }
}
