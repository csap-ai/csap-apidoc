package ai.csap.apidoc.team.sso;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import ai.csap.apidoc.team.common.ApiException;

/** 进行中的授权请求,内存保存(单实例部署),一次性使用。 */
@Component
public class OidcStates {

    static final long TTL_MS = 600_000L;
    /** 发起接口免登录,限制总量避免被刷爆内存 */
    private static final int MAX = 10_000;

    public record Pending(String provider, String browser, String nonce, String verifier, String returnTo, long expiresAt) {
    }

    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    /** 32 字节随机数,base64url(43 字符,符合 PKCE verifier 要求)。 */
    public String random() {
        byte[] b = new byte[32];
        random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public void put(String state, Pending p) {
        long now = System.currentTimeMillis();
        if (pending.size() >= 1000) {
            pending.values().removeIf(x -> x.expiresAt() <= now);
        }
        if (pending.size() >= MAX) {
            throw ApiException.locked("登录请求过多,请稍后再试");
        }
        pending.put(state, p);
    }

    /** 取出并作废;不存在、过期、不是这个浏览器或这个提供方发起的返回 null。 */
    public Pending take(String state, String provider, String browser) {
        if (state == null || browser == null) {
            return null;
        }
        Pending p = pending.get(state);
        if (p == null || !p.browser().equals(browser) || !p.provider().equals(provider)) {
            return null;
        }
        if (!pending.remove(state, p) || p.expiresAt() <= System.currentTimeMillis()) {
            return null;
        }
        return p;
    }
}
