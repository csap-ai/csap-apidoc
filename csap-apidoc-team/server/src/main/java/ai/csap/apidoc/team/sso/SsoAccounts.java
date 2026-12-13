package ai.csap.apidoc.team.sso;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import ai.csap.apidoc.team.audit.AuditService;
import ai.csap.apidoc.team.auth.Actor;
import ai.csap.apidoc.team.auth.Role;
import ai.csap.apidoc.team.config.TeamProperties;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.user.UserService;

/** SSO 账号绑定与组映射(契约 team-1.6 §3.3)。 */
@Component
public class SsoAccounts {

    private static final Logger log = LoggerFactory.getLogger(SsoAccounts.class);
    /** 不是合法的 BCrypt 哈希,任何密码都匹配不上 */
    private static final String NO_PASSWORD = "!sso:";
    /** grant 表里代表"管理员"的项目 id */
    private static final long ADMIN_GRANT = 0L;

    private final Db db;
    private final UserService users;
    private final AuditService audit;

    public SsoAccounts(Db db, UserService users, AuditService audit) {
        this.db = db;
        this.users = users;
        this.audit = audit;
    }

    /** 提供方给出的身份。 */
    public record Identity(String subject, String username, String displayName, Set<String> groups) {
    }

    /** 找到或建立账号并按组同步;不允许登录时抛 {@link OidcException}。 */
    public UserService.UserRow login(TeamProperties.Provider p, Identity id, String ip) {
        if (!p.getAllowedGroups().isEmpty() && p.getAllowedGroups().stream().noneMatch(id.groups()::contains)) {
            throw new OidcException(OidcException.DENIED, id.username() + " 不在允许登录的组里");
        }
        try {
            return db.inTx(() -> resolve(p, id, ip));
        } catch (DuplicateKeyException e) {
            // 同一个人同时首次登录:另一个请求已经建好
            return db.inTx(() -> resolve(p, id, ip));
        }
    }

    private UserService.UserRow resolve(TeamProperties.Provider p, Identity id, String ip) {
        long now = System.currentTimeMillis();
        Long bound = db.one("SELECT user_id FROM csap_team_oidc_identity WHERE provider = ? AND subject = ?",
                (rs, i) -> rs.getLong(1), p.getId(), id.subject());
        UserService.UserRow u = bound == null ? null : users.byId(bound);
        if (u == null) {
            u = linkOrCreate(p, id, ip);
            db.update("INSERT INTO csap_team_oidc_identity (provider, subject, user_id, created_at, last_login_at)"
                    + " VALUES (?, ?, ?, ?, ?)", p.getId(), id.subject(), u.id(), now, now);
        } else {
            db.update("UPDATE csap_team_oidc_identity SET last_login_at = ? WHERE provider = ? AND subject = ?", now,
                    p.getId(), id.subject());
        }
        if (!"ACTIVE".equals(u.status())) {
            throw new OidcException(OidcException.DISABLED, u.username() + " 已停用");
        }
        syncProjects(p, id, u);
        syncAdmin(p, id, u);
        return users.byId(u.id());
    }

    private UserService.UserRow linkOrCreate(TeamProperties.Provider p, Identity id, String ip) {
        if (p.isLinkByUsername()) {
            UserService.UserRow same = users.byUsername(id.username());
            // 管理员账号不自动绑定:提供方里能起任意用户名的人会借此拿到管理权限
            if (same != null && !"ADMIN".equals(same.orgRole())
                    && db.count("SELECT COUNT(*) FROM csap_team_oidc_identity WHERE provider = ? AND user_id = ?",
                            p.getId(), same.id()) == 0) {
                return same;
            }
        }
        if (!p.isAutoCreate()) {
            throw new OidcException(OidcException.NO_ACCOUNT, id.username() + " 没有账号");
        }
        String name = freeUsername(id);
        String display = id.displayName() == null || id.displayName().isBlank() ? name : id.displayName().trim();
        if (display.length() > 128) {
            display = display.substring(0, 128);
        }
        long now = System.currentTimeMillis();
        long userId = db.insert("INSERT INTO csap_team_user (username, display_name, password_hash, status, org_role,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', 'MEMBER', ?, ?)", name, display,
                NO_PASSWORD + java.util.UUID.randomUUID(), now, now);
        audit.logAs(Actor.system(), "user.create").reason(name + " (MEMBER) 由 SSO " + p.getId() + " 首次登录创建,来自 " + ip).save();
        return users.byId(userId);
    }

    /** 只保留账号允许的字符;重名加 -2、-3。 */
    private String freeUsername(Identity id) {
        String base = id.username() == null ? "" : id.username().replaceAll("[^A-Za-z0-9._@-]", "");
        if (base.length() < 2) {
            base = "sso-" + Integer.toHexString(id.subject().hashCode());
        }
        if (base.length() > 60) {
            base = base.substring(0, 60);
        }
        String name = base;
        for (int i = 2; users.byUsername(name) != null; i++) {
            name = base + "-" + i;
        }
        return name;
    }

    private Map<Long, String> grants(long userId, String provider) {
        Map<Long, String> out = new LinkedHashMap<>();
        db.query("SELECT project_id, role FROM csap_team_oidc_grant WHERE user_id = ? AND provider = ?", (rs, i) -> {
            out.put(rs.getLong(1), rs.getString(2));
            return null;
        }, userId, provider);
        return out;
    }

    /** 只动 SSO 自己加的成员关系;当前值和授予记录不一致 = 管理员手工改过,以手工为准。 */
    private void syncProjects(TeamProperties.Provider p, Identity id, UserService.UserRow u) {
        Map<Long, Role> wanted = new LinkedHashMap<>();
        for (TeamProperties.Mapping m : p.getMappings()) {
            if (!id.groups().contains(m.getGroup())) {
                continue;
            }
            Long project = db.one("SELECT id FROM csap_team_project WHERE name = ?", (rs, i) -> rs.getLong(1), m.getProject());
            if (project == null) {
                log.warn("OIDC {} 的映射指向不存在的项目: {}", p.getId(), m.getProject());
                continue;
            }
            Role role = Role.parse(m.getRole());
            wanted.merge(project, role, (a, b) -> a.atLeast(b) ? a : b);
        }
        Map<Long, String> granted = grants(u.id(), p.getId());
        Set<Long> projects = new LinkedHashSet<>(wanted.keySet());
        projects.addAll(granted.keySet());
        projects.remove(ADMIN_GRANT);
        for (Long project : projects) {
            String current = db.one("SELECT role FROM csap_team_member WHERE project_id = ? AND user_id = ?",
                    (rs, i) -> rs.getString(1), project, u.id());
            String grant = granted.get(project);
            String want = wanted.containsKey(project) ? wanted.get(project).name() : null;
            if (grant == null) {
                if (current == null && want != null) {
                    db.update("INSERT INTO csap_team_member (project_id, user_id, role, created_at) VALUES (?, ?, ?, ?)",
                            project, u.id(), want, System.currentTimeMillis());
                    db.update("INSERT INTO csap_team_oidc_grant (user_id, provider, project_id, role) VALUES (?, ?, ?, ?)",
                            u.id(), p.getId(), project, want);
                    member(p, u, "member.update", project, null, want);
                }
            } else if (grant.equals(current)) {
                if (want == null) {
                    db.update("DELETE FROM csap_team_member WHERE project_id = ? AND user_id = ?", project, u.id());
                    db.update("DELETE FROM csap_team_oidc_grant WHERE user_id = ? AND provider = ? AND project_id = ?",
                            u.id(), p.getId(), project);
                    member(p, u, "member.remove", project, current, null);
                } else if (!want.equals(current)) {
                    db.update("UPDATE csap_team_member SET role = ? WHERE project_id = ? AND user_id = ?", want, project, u.id());
                    db.update("UPDATE csap_team_oidc_grant SET role = ? WHERE user_id = ? AND provider = ? AND project_id = ?",
                            want, u.id(), p.getId(), project);
                    member(p, u, "member.update", project, current, want);
                }
            }
        }
    }

    private void member(TeamProperties.Provider p, UserService.UserRow u, String action, long project, String before, String after) {
        audit.logAs(Actor.system(), action).project(project).before(before).after(after)
                .reason(u.username() + " (SSO " + p.getId() + " 组同步)").save();
    }

    private void syncAdmin(TeamProperties.Provider p, Identity id, UserService.UserRow u) {
        boolean should = p.getAdminGroups().stream().anyMatch(id.groups()::contains);
        boolean granted = grants(u.id(), p.getId()).containsKey(ADMIN_GRANT);
        boolean admin = "ADMIN".equals(u.orgRole());
        String role = null;
        if (should && !admin && !granted) {
            db.update("INSERT INTO csap_team_oidc_grant (user_id, provider, project_id, role) VALUES (?, ?, ?, 'ADMIN')",
                    u.id(), p.getId(), ADMIN_GRANT);
            role = "ADMIN";
        } else if (!should && granted && admin
                && db.count("SELECT COUNT(*) FROM csap_team_user WHERE status = 'ACTIVE' AND org_role = 'ADMIN'") > 1) {
            db.update("DELETE FROM csap_team_oidc_grant WHERE user_id = ? AND provider = ? AND project_id = ?",
                    u.id(), p.getId(), ADMIN_GRANT);
            role = "MEMBER";
        }
        if (role != null) {
            db.update("UPDATE csap_team_user SET org_role = ?, updated_at = ? WHERE id = ?", role, System.currentTimeMillis(), u.id());
            audit.logAs(Actor.system(), "user.update").before(u.orgRole()).after(role)
                    .reason(u.username() + " 修改: orgRole (SSO " + p.getId() + " 组同步)").save();
        }
    }
}
