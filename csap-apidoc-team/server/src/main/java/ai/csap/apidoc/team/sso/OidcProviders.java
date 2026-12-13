package ai.csap.apidoc.team.sso;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import ai.csap.apidoc.team.auth.Role;
import ai.csap.apidoc.team.config.TeamProperties;

/** 配置里的 OIDC 提供方;启动时校验,配置错误直接启动失败。 */
@Component
public class OidcProviders {

    private static final Logger log = LoggerFactory.getLogger(OidcProviders.class);
    private static final Pattern ID = Pattern.compile("[a-z0-9-]{1,32}");

    private final TeamProperties props;

    public OidcProviders(TeamProperties props) {
        this.props = props;
        validate();
    }

    private void validate() {
        Set<String> ids = new HashSet<>();
        for (TeamProperties.Provider p : all()) {
            require(p.getId() != null && ID.matcher(p.getId()).matches(), "id 只能是 [a-z0-9-]{1,32}: " + p.getId());
            require(ids.add(p.getId()), "id 重复: " + p.getId());
            require(http(p.getIssuer()), p.getId() + ".issuer 必须是 http(s) 地址");
            require(p.getClientId() != null && !p.getClientId().isBlank(), p.getId() + ".client-id 必填");
            for (TeamProperties.Mapping m : p.getMappings()) {
                require(m.getGroup() != null && m.getProject() != null && Role.parse(m.getRole()) != null,
                        p.getId() + ".mappings 每项要有 group、project 和 role(VIEWER / DEVELOPER / MAINTAINER)");
            }
            if (p.getIssuer().startsWith("http:")) {
                log.warn("OIDC 提供方 {} 的 issuer 使用明文 http,只应用于本机测试", p.getId());
            }
        }
        if (!all().isEmpty()) {
            require(http(props.getPublicUrl()), "配置了 OIDC 时 csap.team.public-url 必填(http(s) 地址)");
        } else if (!props.getAuth().isLocalLogin()) {
            log.warn("local-login=false 但没有配置 OIDC 提供方,只有应急管理员能登录");
        }
    }

    private static boolean http(String url) {
        return url != null && (url.startsWith("https://") || url.startsWith("http://"));
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalStateException("csap.team.auth.oidc 配置错误:" + message);
        }
    }

    public List<TeamProperties.Provider> all() {
        return props.getAuth().getOidc().getProviders();
    }

    public TeamProperties.Provider get(String id) {
        return all().stream().filter(p -> p.getId().equals(id)).findFirst().orElse(null);
    }

    /** public-url 去掉末尾斜杠。 */
    public String publicUrl() {
        String u = props.getPublicUrl();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    public String redirectUri(TeamProperties.Provider p) {
        return publicUrl() + "/api/v1/auth/oidc/" + p.getId() + "/callback";
    }
}
