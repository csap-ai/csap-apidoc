package ai.csap.apidoc.team.sso;

/** 登录失败:{@code code} 给浏览器(固定枚举),message 只进审计和日志。 */
public class OidcException extends RuntimeException {

    public static final String PROVIDER = "provider";
    public static final String TOKEN = "token";
    public static final String DENIED = "denied";
    public static final String NO_ACCOUNT = "no_account";
    public static final String DISABLED = "disabled";

    private final transient String code;

    public OidcException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
