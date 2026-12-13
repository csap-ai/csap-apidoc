package ai.csap.apidoc.team.audit;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ai.csap.apidoc.team.auth.Role;
import ai.csap.apidoc.team.change.HiddenItems;
import ai.csap.apidoc.team.perm.ApiAcl;
import ai.csap.apidoc.team.perm.Scope;

/**
 * 非管理员能看到哪些审计记录(契约 team-1.6 第 2.3 节):项目角色够的记录,去掉角色被覆盖得不够的服务、
 * 看不到的规则和修改单;外加靠覆盖够到角色的服务。
 */
public record AuditVisibility(Set<Long> projects, Set<String> deniedServices, Set<Long> memberProjects, Set<String> grantedServices,
                              Map<String, List<ApiAcl>> hiddenApis, HiddenItems hiddenItems) {

    public static AuditVisibility of(Scope scope, Role min) {
        return new AuditVisibility(scope.projectsAtLeast(min), scope.overriddenBelow(min), scope.memberProjects(),
                scope.overriddenAtLeast(min), scope.hiddenByService(), HiddenItems.of(scope));
    }

    public boolean nothing() {
        return projects.isEmpty() && grantedServices.isEmpty();
    }

    void apply(StringBuilder w, List<Object> args) {
        List<String> or = new ArrayList<>();
        if (!projects.isEmpty()) {
            String s = "project_id IN " + marks(projects, args);
            if (!deniedServices.isEmpty()) {
                s += " AND (service IS NULL OR service NOT IN " + marks(deniedServices, args) + ")";
            }
            or.add("(" + s + ")");
        }
        if (!grantedServices.isEmpty() && !memberProjects.isEmpty()) {
            String s = "service IN " + marks(grantedServices, args);
            or.add("(" + s + " AND project_id IN " + marks(memberProjects, args) + ")");
        }
        if (or.isEmpty()) {
            w.append(" AND 1 = 0");
            return;
        }
        w.append(" AND (").append(String.join(" OR ", or)).append(')');
        hiddenApis.forEach((service, apis) -> {
            w.append(" AND (service IS NULL OR service <> ? OR rule_key IS NULL OR rule_key NOT IN ");
            args.add(service);
            w.append(marks(apis.stream().map(ApiAcl::apiKey).toList(), args)).append(')');
            // 忽略清单里可能写着接口名
            w.append(" AND (service IS NULL OR service <> ? OR action <> 'diff_ignore.update')");
            args.add(service);
        });
        if (hiddenItems != null) {
            w.append(" AND (change_id IS NULL OR change_id NOT IN (SELECT change_id FROM csap_team_change_item WHERE ")
                    .append(hiddenItems.sql()).append("))");
            args.addAll(hiddenItems.args());
        }
    }

    private static String marks(Collection<?> values, List<Object> args) {
        args.addAll(values);
        return "(" + String.join(", ", Collections.nCopies(values.size(), "?")) + ")";
    }
}
