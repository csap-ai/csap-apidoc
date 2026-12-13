package ai.csap.apidoc.team.metrics;

import java.util.List;
import java.util.regex.Pattern;

import ai.csap.apidoc.team.perm.ApiAcl;
import ai.csap.apidoc.team.perm.DocFilter;

/**
 * 监控数据里的敏感接口:上报的只有"方法 + 路由模板",按敏感设置记录的方法和路径匹配(契约 team-1.6 第 4.5 节)。
 */
final class SensitiveEndpoints {

    /** 路径变量的名字、正则两端可能写得不一样,统一成 {} 再比。 */
    private static final Pattern VARIABLE = Pattern.compile("\\{(?:[^{}]|\\{[^{}]*})*}");

    private SensitiveEndpoints() {
    }

    private static String shape(String path) {
        return VARIABLE.matcher(DocFilter.normalize(path)).replaceAll("{}");
    }

    /**
     * 这个接口是否属于其中某条设置。某条设置还没记到方法或路径时无法判断,当作匹配(整个服务的监控数据都不给看),
     * 与 MCP 调用记录的处理一致。
     */
    static boolean matches(List<ApiAcl> acls, String method, String path) {
        if (acls.isEmpty()) {
            return false;
        }
        String verb = "HEAD".equals(method) ? "GET" : method;
        String shape = shape(path);
        return acls.stream().anyMatch(a -> a.methods().isEmpty() || a.paths().isEmpty()
                || (a.methods().contains("ANY") || a.methods().contains(method) || a.methods().contains(verb))
                && a.paths().stream().anyMatch(p -> shape(p).equals(shape)));
    }
}
