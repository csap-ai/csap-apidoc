package ai.csap.apidoc.team.auth;

import org.springframework.stereotype.Component;

import ai.csap.apidoc.team.config.TeamProperties;

/** 本地密码登录是否可用(契约 team-1.6 §3.4)。 */
@Component
public class LoginPolicy {

    public static final String PASSWORD = "password";
    public static final String OIDC_PREFIX = "oidc:";

    private final TeamProperties props;

    public LoginPolicy(TeamProperties props) {
        this.props = props;
    }

    /** 关闭本地登录后,只有应急管理员能用密码;名单为空 = 任何管理员。 */
    public boolean passwordAllowed(String username, boolean admin) {
        TeamProperties.Auth auth = props.getAuth();
        if (auth.isLocalLogin()) {
            return true;
        }
        return admin && (auth.getEmergencyAdmins().isEmpty()
                || auth.getEmergencyAdmins().stream().anyMatch(n -> n.equalsIgnoreCase(username)));
    }

    /** 已签发的会话现在是否仍然有效:提供方被删掉、本地登录被关掉后,对应会话失效。 */
    public boolean sessionAllowed(String method, String username, boolean admin) {
        if (method.startsWith(OIDC_PREFIX)) {
            String id = method.substring(OIDC_PREFIX.length());
            return props.getAuth().getOidc().getProviders().stream().anyMatch(p -> id.equals(p.getId()));
        }
        return passwordAllowed(username, admin);
    }
}
