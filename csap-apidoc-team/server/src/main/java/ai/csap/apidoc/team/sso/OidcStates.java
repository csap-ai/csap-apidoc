package ai.csap.apidoc.team.sso;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.db.Db;

/**
 * 进行中的授权请求,存主库表 {@code csap_team_oidc_state},一次性使用。
 * <p>库里只有 state 和浏览器 Cookie 的 SHA-256;PKCE verifier 用 AES-256-GCM 加密,密钥由原始 state 派生,
 * state 本身不入库,所以只拿到数据库解不出 verifier,也不用另外管理密钥。
 */
@Component
public class OidcStates {

    static final long TTL_MS = 600_000L;
    /** 发起接口免登录,限制总量避免被刷爆数据库;并发时可能略超 */
    static final int MAX = 10_000;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final Logger log = LoggerFactory.getLogger(OidcStates.class);

    public record Pending(String provider, String browser, String nonce, String verifier, String returnTo, long expiresAt) {
        /** verifier、浏览器绑定不进日志。 */
        @Override
        public String toString() {
            return "Pending[provider=" + provider + ", expiresAt=" + expiresAt + "]";
        }
    }

    private final Db db;
    private final SecureRandom random = new SecureRandom();

    public OidcStates(Db db) {
        this.db = db;
    }

    /** 32 字节随机数,base64url(43 字符,符合 PKCE verifier 要求)。 */
    public String random() {
        byte[] b = new byte[32];
        random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public void put(String state, Pending p) {
        if (size() >= MAX) {
            purgeExpired();
            if (size() >= MAX) {
                throw ApiException.locked("登录请求过多,请稍后再试");
            }
        }
        String id = hash(state);
        db.update("INSERT INTO csap_team_oidc_state (state_hash, provider, browser_hash, nonce, verifier_enc, return_to, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, p.provider(), hash(p.browser()), p.nonce(), encrypt(state, p.verifier()), p.returnTo(), p.expiresAt());
    }

    /** 取出并作废;不存在、过期、不是这个浏览器或这个提供方发起的返回 null。 */
    public Pending take(String state, String provider, String browser) {
        if (state == null || browser == null) {
            return null;
        }
        String id = hash(state);
        Row row = db.one("SELECT nonce, verifier_enc, return_to, expires_at FROM csap_team_oidc_state"
                        + " WHERE state_hash = ? AND provider = ? AND browser_hash = ?",
                (rs, i) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4)),
                id, provider, hash(browser));
        // 并发的回调都能读到这一行,但只有删掉它的那个拿得到结果
        if (row == null || db.update("DELETE FROM csap_team_oidc_state WHERE state_hash = ?", id) != 1
                || row.expiresAt() <= System.currentTimeMillis()) {
            return null;
        }
        String verifier = decrypt(state, row.verifierEnc());
        return verifier == null ? null : new Pending(provider, browser, row.nonce(), verifier, row.returnTo(), row.expiresAt());
    }

    /** 清掉没走完的登录。 */
    @Scheduled(initialDelay = 60, fixedDelay = 300, timeUnit = TimeUnit.SECONDS)
    public void purgeExpired() {
        db.update("DELETE FROM csap_team_oidc_state WHERE expires_at <= ?", System.currentTimeMillis());
    }

    private long size() {
        return db.count("SELECT COUNT(*) FROM csap_team_oidc_state");
    }

    private record Row(String nonce, String verifierEnc, String returnTo, long expiresAt) {
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 和表里的 state_hash 用途分开:以 state 为 HMAC 密钥派生。 */
    private static SecretKeySpec key(String state) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(state.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return new SecretKeySpec(mac.doFinal("csap-team/oidc-verifier".getBytes(StandardCharsets.US_ASCII)), "AES");
    }

    private String encrypt(String state, String plain) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key(state), new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 密文被改过返回 null。 */
    private static String decrypt(String state, String encoded) {
        try {
            byte[] all = Base64.getDecoder().decode(encoded);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(state), new GCMParameterSpec(TAG_BITS, all, 0, IV_BYTES));
            return new String(c.doFinal(all, IV_BYTES, all.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            log.warn("进行中的 SSO 登录数据无法解密,已丢弃");
            return null;
        }
    }
}
