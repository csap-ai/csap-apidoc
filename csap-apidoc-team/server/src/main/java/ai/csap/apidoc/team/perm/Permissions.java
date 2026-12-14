package ai.csap.apidoc.team.perm;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import ai.csap.apidoc.team.auth.Role;
import ai.csap.apidoc.team.auth.SessionUser;
import ai.csap.apidoc.team.db.Db;

/** 服务级角色覆盖与接口级标记的存取,以及用户权限快照。 */
@Component
public class Permissions {

    private static final int MAX_METHODS = 255;

    private final Db db;

    public Permissions(Db db) {
        this.db = db;
    }

    public Scope scope(SessionUser u) {
        Map<Long, Role> members = new HashMap<>();
        Map<String, Long> projects = new HashMap<>();
        Map<String, String> overrides = new HashMap<>();
        Map<String, Map<String, ApiAcl>> acls = new LinkedHashMap<>();
        if (!u.isAdmin()) {
            db.query("SELECT project_id, role FROM csap_team_member WHERE user_id = ?", (rs, i) -> {
                Role r = Role.parse(rs.getString(2));
                if (r != null) {
                    members.put(rs.getLong(1), r);
                }
                return null;
            }, u.id());
            db.query("SELECT service, project_id FROM csap_team_project_service", (rs, i) -> {
                String s = rs.getString(1);
                long p = rs.getLong(2);
                projects.put(s, rs.wasNull() ? null : p);
                return null;
            });
            db.query("SELECT service, role FROM csap_team_service_role WHERE user_id = ?",
                    (rs, i) -> overrides.put(rs.getString(1), rs.getString(2)), u.id());
        }
        // 管理员也需要接口标记:锁定状态要展示
        for (ApiAcl a : allAcls()) {
            acls.computeIfAbsent(a.service(), k -> new LinkedHashMap<>()).put(a.apiKey(), a);
        }
        return new Scope(u.isAdmin(), members, projects, overrides, acls);
    }

    // ---- 角色覆盖 ----

    /** userId -> 覆盖值。 */
    public Map<Long, String> overrides(String service) {
        Map<Long, String> out = new HashMap<>();
        db.query("SELECT user_id, role FROM csap_team_service_role WHERE service = ?",
                (rs, i) -> out.put(rs.getLong(1), rs.getString(2)), service);
        return out;
    }

    public String override(String service, long userId) {
        return db.one("SELECT role FROM csap_team_service_role WHERE service = ? AND user_id = ?", (rs, i) -> rs.getString(1),
                service, userId);
    }

    /** role 为 null = 取消覆盖。 */
    public void saveOverride(String service, long userId, String role, String by) {
        if (role == null) {
            db.update("DELETE FROM csap_team_service_role WHERE service = ? AND user_id = ?", service, userId);
            return;
        }
        long now = System.currentTimeMillis();
        String update = "UPDATE csap_team_service_role SET role = ?, updated_by = ?, updated_at = ? WHERE service = ? AND user_id = ?";
        if (db.update(update, role, by, now, service, userId) == 0) {
            try {
                db.update("INSERT INTO csap_team_service_role (service, user_id, role, updated_by, updated_at) VALUES (?, ?, ?, ?, ?)",
                        service, userId, role, by, now);
            } catch (DuplicateKeyException e) {
                db.update(update, role, by, now, service, userId);
            }
        }
    }

    // ---- 接口标记 ----

    private static final String ACL_COLS = "service, api_key, min_role, rules_locked, methods, paths, updated_by, updated_at";

    private static ApiAcl map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new ApiAcl(rs.getString(1), rs.getString(2), Role.parse(rs.getString(3)), rs.getInt(4) == 1, lines(rs.getString(5)),
                lines(rs.getString(6)), rs.getString(7), rs.getLong(8));
    }

    private static List<String> lines(String s) {
        return s == null || s.isEmpty() ? List.of() : List.of(s.split("\n"));
    }

    private static String join(List<String> l, int max) {
        StringBuilder sb = new StringBuilder();
        for (String s : l) {
            if (sb.length() + s.length() + 1 > max) {
                break;
            }
            sb.append(sb.length() == 0 ? "" : "\n").append(s);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    public List<ApiAcl> allAcls() {
        return db.query("SELECT " + ACL_COLS + " FROM csap_team_api_acl ORDER BY service, api_key", Permissions::map);
    }

    public List<ApiAcl> acls(String service) {
        return db.query("SELECT " + ACL_COLS + " FROM csap_team_api_acl WHERE service = ? ORDER BY api_key", Permissions::map, service);
    }

    public ApiAcl acl(String service, String apiKey) {
        return db.one("SELECT " + ACL_COLS + " FROM csap_team_api_acl WHERE service = ? AND api_key = ?", Permissions::map,
                service, apiKey);
    }

    /** 敏感接口的规则键(通知打码用)。 */
    public Set<String> sensitiveKeys(String service) {
        Set<String> out = new LinkedHashSet<>();
        acls(service).forEach(a -> {
            if (a.minRole() != null) {
                out.add(a.apiKey());
            }
        });
        return out;
    }

    /** minRole 为 null 且不锁定 = 删除设置。 */
    public void saveAcl(String service, String apiKey, Role minRole, boolean locked, List<String> methods, List<String> paths,
                        String by) {
        if (minRole == null && !locked) {
            db.update("DELETE FROM csap_team_api_acl WHERE service = ? AND api_key = ?", service, apiKey);
            return;
        }
        long now = System.currentTimeMillis();
        String role = minRole == null ? null : minRole.name();
        String update = "UPDATE csap_team_api_acl SET min_role = ?, rules_locked = ?, methods = ?, paths = ?, updated_by = ?,"
                + " updated_at = ? WHERE service = ? AND api_key = ?";
        String m = join(methods, MAX_METHODS);
        String p = join(paths, 4000);
        if (db.update(update, role, locked ? 1 : 0, m, p, by, now, service, apiKey) == 0) {
            try {
                db.update("INSERT INTO csap_team_api_acl (service, api_key, min_role, rules_locked, methods, paths, updated_by,"
                        + " updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", service, apiKey, role, locked ? 1 : 0, m, p, by, now);
            } catch (DuplicateKeyException e) {
                db.update(update, role, locked ? 1 : 0, m, p, by, now, service, apiKey);
            }
        }
    }

    /** 拉到新文档后,把设置过的接口新出现的方法和路径追加进去(只增不减,过滤宁多勿少)。 */
    public void learn(ApiAcl a, Set<String> methods, Set<String> paths) {
        Set<String> m = new LinkedHashSet<>(a.methods());
        Set<String> p = new LinkedHashSet<>(a.paths());
        boolean changed = m.addAll(methods) | p.addAll(paths);
        if (changed) {
            db.update("UPDATE csap_team_api_acl SET methods = ?, paths = ? WHERE service = ? AND api_key = ?",
                    join(new ArrayList<>(m), MAX_METHODS), join(new ArrayList<>(p), 4000), a.service(), a.apiKey());
        }
    }
}
