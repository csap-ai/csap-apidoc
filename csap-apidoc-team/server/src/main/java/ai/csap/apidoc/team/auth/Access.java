package ai.csap.apidoc.team.auth;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.perm.Permissions;
import ai.csap.apidoc.team.perm.Scope;

/** 权限判断(契约第 3 节)。管理员在所有项目里等同维护者。 */
@Component
public class Access {

    private final Db db;

    private final Permissions permissions;

    public Access(Db db, Permissions permissions) {
        this.db = db;
        this.permissions = permissions;
    }

    /** 当前登录用户的权限快照(服务级覆盖、敏感接口)。 */
    public Scope scope() {
        return permissions.scope(user());
    }

    public Scope scope(SessionUser u) {
        return permissions.scope(u);
    }

    public SessionUser user() {
        SessionUser u = RequestContext.user();
        if (u == null) {
            throw ApiException.unauthorized("请先登录");
        }
        return u;
    }

    public SessionUser admin() {
        SessionUser u = user();
        if (!u.isAdmin()) {
            throw ApiException.forbidden("需要管理员权限");
        }
        return u;
    }

    /** 用户在项目里的实际角色,管理员为 MAINTAINER,无关系为 null。 */
    public Role roleIn(SessionUser u, long projectId) {
        if (u.isAdmin()) {
            return Role.MAINTAINER;
        }
        return memberRole(u.id(), projectId);
    }

    public Role memberRole(long userId, long projectId) {
        String r = db.one("SELECT role FROM csap_team_member WHERE project_id = ? AND user_id = ?",
                (rs, i) -> rs.getString(1), projectId, userId);
        return Role.parse(r);
    }

    public SessionUser requireRole(long projectId, Role min) {
        SessionUser u = user();
        Role r = roleIn(u, projectId);
        if (r == null || !r.atLeast(min)) {
            throw ApiException.forbidden("没有权限执行此操作");
        }
        return u;
    }

    /** 用户至少有 min 角色的项目 id;管理员返回 null(表示全部)。 */
    public Set<Long> projectsWith(SessionUser u, Role min) {
        if (u.isAdmin()) {
            return null;
        }
        List<String[]> rows = db.query("SELECT project_id, role FROM csap_team_member WHERE user_id = ?",
                (rs, i) -> new String[] {String.valueOf(rs.getLong(1)), rs.getString(2)}, u.id());
        Set<Long> out = new HashSet<>();
        for (String[] r : rows) {
            Role role = Role.parse(r[1]);
            if (role != null && role.atLeast(min)) {
                out.add(Long.parseLong(r[0]));
            }
        }
        return out;
    }

    public Long projectOfService(String service) {
        return db.one("SELECT project_id FROM csap_team_project_service WHERE service = ?", (rs, i) -> {
            long v = rs.getLong(1);
            return rs.wasNull() ? null : v;
        }, service);
    }

    /** 能否查看某服务(管理员全部;其他人按有效角色,契约 team-1.6 第 2.1 节)。 */
    public boolean canViewService(SessionUser u, String service) {
        return u.isAdmin() || scope(u).canView(service);
    }

    public Scope requireViewService(String service) {
        Scope s = scope();
        if (!s.canView(service)) {
            throw ApiException.notFound("服务不存在或无权查看");
        }
        return s;
    }

    /** 能看服务里的这个接口(敏感接口对角色不够的人按不存在处理)。 */
    public Scope requireViewApi(String service, String apiKey) {
        Scope s = requireViewService(service);
        if (!s.canView(service, apiKey)) {
            throw ApiException.notFound("规则不存在或无权查看");
        }
        return s;
    }

    /** 有效角色至少为 min:看不到返回 NOT_FOUND,看得到但不够返回 FORBIDDEN。 */
    public Scope requireServiceRole(String service, Role min) {
        Scope s = requireViewService(service);
        if (!s.atLeast(service, min)) {
            throw ApiException.forbidden("没有权限执行此操作");
        }
        return s;
    }
}
