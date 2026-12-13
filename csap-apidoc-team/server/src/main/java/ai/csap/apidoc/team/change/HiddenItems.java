package ai.csap.apidoc.team.change;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import ai.csap.apidoc.team.perm.ApiAcl;
import ai.csap.apidoc.team.perm.Scope;

/**
 * 本人看不到的修改单条目,写成 {@code csap_team_change_item} 上的 SQL 条件:覆盖为不可见的服务,或敏感接口。
 * 含任何一条这样规则的修改单整张不可见。
 */
public record HiddenItems(String sql, List<Object> args) {

    /** 没有要过滤的返回 null。 */
    public static HiddenItems of(Scope scope) {
        List<String> parts = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        Set<String> denied = scope.deniedServices();
        if (!denied.isEmpty()) {
            parts.add("service IN (" + marks(denied.size()) + ")");
            args.addAll(denied);
        }
        scope.hiddenByService().forEach((service, apis) -> {
            if (denied.contains(service)) {
                return;
            }
            parts.add("(service = ? AND rule_key IN (" + marks(apis.size()) + "))");
            args.add(service);
            apis.stream().map(ApiAcl::apiKey).forEach(args::add);
        });
        return parts.isEmpty() ? null : new HiddenItems(String.join(" OR ", parts), args);
    }

    private static String marks(int n) {
        return String.join(", ", Collections.nCopies(n, "?"));
    }
}
