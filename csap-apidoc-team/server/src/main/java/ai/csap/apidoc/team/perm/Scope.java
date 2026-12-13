package ai.csap.apidoc.team.perm;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ai.csap.apidoc.team.auth.Role;

/**
 * 某个用户此刻的权限快照:有效角色、看不到的接口、能不能改规则。管理员不受覆盖和敏感标记限制。
 * 每个请求现查现用,不缓存。
 */
public final class Scope {

    /** 覆盖值:不可见。 */
    public static final String NONE = "NONE";

    private final boolean admin;
    private final Map<Long, Role> memberRoles;
    private final Map<String, Long> serviceProjects;
    private final Map<String, String> overrides;
    private final Map<String, Map<String, ApiAcl>> acls;

    Scope(boolean admin, Map<Long, Role> memberRoles, Map<String, Long> serviceProjects, Map<String, String> overrides,
          Map<String, Map<String, ApiAcl>> acls) {
        this.admin = admin;
        this.memberRoles = memberRoles;
        this.serviceProjects = serviceProjects;
        this.overrides = overrides;
        this.acls = acls;
    }

    public boolean admin() {
        return admin;
    }

    /** 在服务上的有效角色;null = 不可见。 */
    public Role role(String service) {
        if (admin) {
            return Role.MAINTAINER;
        }
        Long project = serviceProjects.get(service);
        if (project == null) {
            return null;
        }
        return roleInProject(service, project);
    }

    /**
     * 修改单、历史记录里引用的服务:可能已经删除或换了项目,这时按修改单所在项目的角色判断
     * (覆盖为不可见的仍然不可见)。
     */
    public Role role(String service, long recordedProject) {
        if (admin) {
            return Role.MAINTAINER;
        }
        return roleInProject(service, recordedProject);
    }

    private Role roleInProject(String service, long project) {
        Role member = memberRoles.get(project);
        if (member == null) {
            return null;
        }
        String o = overrides.get(service);
        if (o == null) {
            return member;
        }
        return Role.parse(o); // NONE -> null
    }

    public boolean canView(String service) {
        return role(service) != null;
    }

    public boolean atLeast(String service, Role min) {
        Role r = role(service);
        return r != null && r.atLeast(min);
    }

    public ApiAcl acl(String service, String apiKey) {
        Map<String, ApiAcl> m = acls.get(service);
        return m == null ? null : m.get(apiKey);
    }

    private static boolean hidden(ApiAcl a, Role r) {
        return a.minRole() != null && (r == null || !r.atLeast(a.minRole()));
    }

    /** 服务可见、且接口不因敏感标记而隐藏。 */
    public boolean canView(String service, String apiKey) {
        Role r = role(service);
        if (r == null) {
            return false;
        }
        ApiAcl a = apiKey == null ? null : acl(service, apiKey);
        return admin || a == null || !hidden(a, r);
    }

    /** 修改单里的一条规则对本人是否可见(按修改单所在项目判断)。 */
    public boolean canView(String service, String apiKey, long recordedProject) {
        Role r = role(service, recordedProject);
        if (r == null) {
            return false;
        }
        ApiAcl a = acl(service, apiKey);
        return admin || a == null || !hidden(a, r);
    }

    /** 这个服务里本人看不到的敏感接口。 */
    public List<ApiAcl> hiddenApis(String service) {
        List<ApiAcl> out = new ArrayList<>();
        Map<String, ApiAcl> m = acls.get(service);
        if (admin || m == null) {
            return out;
        }
        Role r = role(service);
        for (ApiAcl a : m.values()) {
            if (hidden(a, r)) {
                out.add(a);
            }
        }
        return out;
    }

    public Set<String> hiddenKeys(String service) {
        Set<String> out = new HashSet<>();
        hiddenApis(service).forEach(a -> out.add(a.apiKey()));
        return out;
    }

    /** 服务名 -> 本人看不到的敏感接口(只含有隐藏项的服务)。 */
    public Map<String, List<ApiAcl>> hiddenByService() {
        Map<String, List<ApiAcl>> out = new LinkedHashMap<>();
        for (String service : acls.keySet()) {
            List<ApiAcl> h = hiddenApis(service);
            if (!h.isEmpty()) {
                out.put(service, h);
            }
        }
        return out;
    }

    /** 被覆盖为不可见的服务。 */
    public Set<String> deniedServices() {
        Set<String> out = new HashSet<>();
        if (!admin) {
            overrides.forEach((s, r) -> {
                if (NONE.equals(r)) {
                    out.add(s);
                }
            });
        }
        return out;
    }

    public boolean locked(String service, String apiKey) {
        ApiAcl a = acl(service, apiKey);
        return a != null && a.rulesLocked();
    }

    /** 覆盖值低于 min 的服务(管理员为空)。 */
    public Set<String> overriddenBelow(Role min) {
        Set<String> out = new HashSet<>();
        if (!admin) {
            overrides.forEach((s, o) -> {
                Role r = Role.parse(o);
                if (r == null || !r.atLeast(min)) {
                    out.add(s);
                }
            });
        }
        return out;
    }

    /** 靠覆盖达到 min 的服务(覆盖生效,即本人是服务所在项目的成员;管理员为空)。 */
    public Set<String> overriddenAtLeast(Role min) {
        Set<String> out = new HashSet<>();
        if (!admin) {
            overrides.keySet().forEach(s -> {
                if (overrides.get(s) != null && atLeast(s, min)) {
                    out.add(s);
                }
            });
        }
        return out;
    }

    /** 有效角色至少为 min 的服务(管理员返回 null,表示全部)。 */
    public Set<String> servicesAtLeast(Role min) {
        if (admin) {
            return null;
        }
        Set<String> out = new HashSet<>();
        serviceProjects.keySet().forEach(s -> {
            if (atLeast(s, min)) {
                out.add(s);
            }
        });
        return out;
    }

    public Set<Long> memberProjects() {
        return memberRoles.keySet();
    }

    public Set<Long> projectsAtLeast(Role min) {
        Set<Long> out = new HashSet<>();
        memberRoles.forEach((id, r) -> {
            if (r.atLeast(min)) {
                out.add(id);
            }
        });
        return out;
    }

    public Long projectOf(String service) {
        return serviceProjects.get(service);
    }
}
