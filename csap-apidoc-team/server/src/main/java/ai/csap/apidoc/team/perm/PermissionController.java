package ai.csap.apidoc.team.perm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import ai.csap.apidoc.team.audit.AuditService;
import ai.csap.apidoc.team.auth.Access;
import ai.csap.apidoc.team.auth.Role;
import ai.csap.apidoc.team.auth.SessionUser;
import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.common.Json;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.docs.DocsService;
import ai.csap.apidoc.team.env.Env;
import ai.csap.apidoc.team.env.Environments;
import ai.csap.apidoc.team.service.ServiceService;
import ai.csap.apidoc.team.user.UserService;

/** 服务级角色覆盖、敏感接口与规则锁定的管理(契约 team-1.6 第 2.4 节)。 */
@RestController
@RequestMapping("/api/v1/services/{service}/permissions")
public class PermissionController {

    private final Permissions permissions;
    private final Access access;
    private final AuditService audit;
    private final ServiceService services;
    private final DocsService docs;
    private final Environments environments;
    private final UserService users;
    private final Db db;

    public PermissionController(Permissions permissions, Access access, AuditService audit, ServiceService services,
                                DocsService docs, Environments environments, UserService users, Db db) {
        this.permissions = permissions;
        this.access = access;
        this.audit = audit;
        this.services = services;
        this.docs = docs;
        this.environments = environments;
        this.users = users;
        this.db = db;
    }

    private ServiceService.Row require(String service) {
        access.requireServiceRole(service, Role.MAINTAINER);
        ServiceService.Row row = services.get(service);
        if (row == null) {
            throw ApiException.notFound("服务不存在");
        }
        return row;
    }

    /** 改角色覆盖:还要是项目维护者(靠覆盖得到维护者的人不行)。 */
    private boolean canManageMembers(ServiceService.Row row) {
        SessionUser u = access.user();
        if (u.isAdmin()) {
            return true;
        }
        return row.projectId() != null && access.memberRole(u.id(), row.projectId()) == Role.MAINTAINER;
    }

    @GetMapping
    public Map<String, Object> get(@PathVariable String service) {
        ServiceService.Row row = require(service);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", service);
        out.put("projectId", row.projectId());
        out.put("canManageMembers", canManageMembers(row));
        out.put("members", members(row));
        out.put("apis", apis(service));
        return out;
    }

    private List<Map<String, Object>> members(ServiceService.Row row) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (row.projectId() == null) {
            return out;
        }
        Map<Long, String> overrides = permissions.overrides(row.service());
        db.query("SELECT u.id, u.username, u.display_name, u.org_role, m.role FROM csap_team_member m"
                + " JOIN csap_team_user u ON u.id = m.user_id WHERE m.project_id = ? ORDER BY u.id", (rs, i) -> {
                    long id = rs.getLong(1);
                    boolean admin = "ADMIN".equals(rs.getString(4));
                    String override = overrides.get(id);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("userId", id);
                    m.put("username", rs.getString(2));
                    m.put("displayName", rs.getString(3));
                    m.put("admin", admin);
                    m.put("projectRole", rs.getString(5));
                    m.put("override", override);
                    m.put("effectiveRole", admin ? "MAINTAINER" : override == null ? rs.getString(5)
                            : Scope.NONE.equals(override) ? Scope.NONE : override);
                    out.add(m);
                    return null;
                }, row.projectId());
        return out;
    }

    /** 各环境缓存的文档里出现过的接口。 */
    private Map<String, DocFilter.Method> docMethods(String service) {
        Map<String, DocFilter.Method> out = new LinkedHashMap<>();
        for (Env e : environments.all()) {
            DocsService.Cached c = docs.cached(e.key(), service);
            if (c == null) {
                continue;
            }
            DocFilter.methods(Json.read(c.json())).forEach((key, m) -> out.merge(key, m, (a, b) -> {
                Set<String> verbs = new LinkedHashSet<>(a.methods());
                verbs.addAll(b.methods());
                Set<String> paths = new LinkedHashSet<>(a.paths());
                paths.addAll(b.paths());
                return new DocFilter.Method(key, a.title(), verbs, paths);
            }));
        }
        return out;
    }

    private List<Map<String, Object>> apis(String service) {
        Map<String, DocFilter.Method> inDoc = docMethods(service);
        Map<String, ApiAcl> set = new LinkedHashMap<>();
        permissions.acls(service).forEach(a -> set.put(a.apiKey(), a));
        Set<String> keys = new LinkedHashSet<>(inDoc.keySet());
        keys.addAll(set.keySet());
        List<Map<String, Object>> out = new ArrayList<>();
        for (String key : keys) {
            DocFilter.Method m = inDoc.get(key);
            ApiAcl a = set.get(key);
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("apiKey", key);
            x.put("title", m == null ? "" : m.title());
            x.put("methods", m != null ? m.methods() : a.methods());
            x.put("paths", m != null ? m.paths() : a.paths());
            x.put("minRole", a == null || a.minRole() == null ? null : a.minRole().name());
            x.put("rulesLocked", a != null && a.rulesLocked());
            x.put("updatedBy", a == null ? null : a.updatedBy());
            x.put("updatedAt", a == null ? null : a.updatedAt());
            x.put("inDoc", m != null);
            out.add(x);
        }
        return out;
    }

    @PutMapping("/members/{userId}")
    public Map<String, Object> putMember(@PathVariable String service, @PathVariable long userId,
                                         @RequestBody Map<String, Object> body) {
        ServiceService.Row row = require(service);
        if (!canManageMembers(row)) {
            throw ApiException.forbidden("只有项目维护者可以改服务角色");
        }
        if (!body.containsKey("role")) {
            throw ApiException.validation("role 必填(null 表示取消覆盖)");
        }
        String role = body.get("role") instanceof String s ? s : null;
        if (body.get("role") != null && (role == null || (Role.parse(role) == null && !Scope.NONE.equals(role)))) {
            throw ApiException.validation("role 只能是 VIEWER / DEVELOPER / MAINTAINER / NONE / null");
        }
        UserService.UserRow target = users.byId(userId);
        if (target == null) {
            throw ApiException.notFound("用户不存在");
        }
        if (role != null) {
            if ("ADMIN".equals(target.orgRole())) {
                throw ApiException.validation("管理员不受服务角色限制");
            }
            if (row.projectId() == null || access.memberRole(userId, row.projectId()) == null) {
                throw ApiException.validation("该用户不是服务所在项目的成员");
            }
        }
        String before = permissions.override(service, userId);
        permissions.saveOverride(service, userId, role, access.user().username());
        audit.log("permission.service_role").project(row.projectId()).service(service).before(before).after(role)
                .reason(target.username()).save();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("userId", userId);
        m.put("override", role);
        return m;
    }

    @PutMapping("/api")
    public Map<String, Object> putApi(@PathVariable String service, @RequestBody Map<String, Object> body) {
        ServiceService.Row row = require(service);
        String key = body.get("apiKey") instanceof String s ? s : null;
        if (key == null || key.isBlank() || key.length() > 512) {
            throw ApiException.validation("apiKey 必填且不超过 512 字");
        }
        Object raw = body.get("minRole");
        Role min = Role.parse(raw instanceof String s ? s : null);
        if (raw != null && (min == null || min == Role.VIEWER)) {
            throw ApiException.validation("minRole 只能是 DEVELOPER / MAINTAINER / null");
        }
        boolean locked = Boolean.TRUE.equals(body.get("rulesLocked"));
        ApiAcl before = permissions.acl(service, key);
        DocFilter.Method m = docMethods(service).get(key);
        List<String> verbs = m != null ? List.copyOf(m.methods()) : before == null ? List.of() : before.methods();
        List<String> paths = m != null ? List.copyOf(m.paths()) : before == null ? List.of() : before.paths();
        permissions.saveAcl(service, key, min, locked, verbs, paths, access.user().username());
        audit.log("permission.api").project(row.projectId()).service(service).rule(key)
                .before(before == null ? null : describe(before.minRole(), before.rulesLocked()))
                .after(describe(min, locked)).save();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("apiKey", key);
        out.put("minRole", min == null ? null : min.name());
        out.put("rulesLocked", locked);
        return out;
    }

    private static String describe(Role min, boolean locked) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("minRole", min == null ? null : min.name());
        m.put("rulesLocked", locked);
        return Json.write(m);
    }
}
