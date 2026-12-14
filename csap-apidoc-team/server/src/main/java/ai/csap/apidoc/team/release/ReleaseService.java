package ai.csap.apidoc.team.release;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import ai.csap.apidoc.team.audit.AuditService;
import ai.csap.apidoc.team.auth.Actor;
import ai.csap.apidoc.team.common.Json;
import ai.csap.apidoc.team.config.TeamProperties;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.env.Env;
import ai.csap.apidoc.team.env.Environments;
import ai.csap.apidoc.team.perm.ApiAcl;
import ai.csap.apidoc.team.perm.Permissions;
import ai.csap.apidoc.team.webhook.WebhookEvent;
import ai.csap.apidoc.team.webhook.WebhookService;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 文档快照与发布记录(契约 team-1.6 第 1 节)。一行快照带着它相对上一份的差异;有差异的行就是一条发布记录。
 * 同一 (环境, 服务) 的 {@link #record} 由调用方(文档中心)串行执行;记录和改忽略清单按服务互斥(团队版单实例部署)。
 */
@Service
public class ReleaseService {

    private static final Logger log = LoggerFactory.getLogger(ReleaseService.class);
    private static final int WEBHOOK_CHANGES = 20;
    private static final int TEXT_LINES = 5;

    private final Db db;
    private final TeamProperties props;
    private final AuditService audit;
    private final WebhookService webhooks;
    private final Environments environments;

    private final Permissions permissions;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public ReleaseService(Db db, TeamProperties props, AuditService audit, WebhookService webhooks, Environments environments,
                          Permissions permissions) {
        this.permissions = permissions;
        this.db = db;
        this.props = props;
        this.audit = audit;
        this.webhooks = webhooks;
        this.environments = environments;
    }

    private record Latest(long id, String hash, String content, String docVersion, String frameworkVersion) {
    }

    private record Owner(Long projectId, String projectName, String frameworkVersion) {
    }

    private Latest latest(String env, String service) {
        List<Latest> l = db.page("SELECT id, content_hash, doc_content, doc_version, framework_version FROM csap_team_doc_snapshot"
                + " WHERE env_key = ? AND service = ? ORDER BY id DESC",
                (rs, i) -> new Latest(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
                0, 1, env, service);
        return l.isEmpty() ? null : l.get(0);
    }

    /** 内容和该 (环境, 服务) 最新的快照不同(或还没有快照)。 */
    public boolean changed(String env, String service, String contentHash) {
        List<String> l = db.page("SELECT content_hash FROM csap_team_doc_snapshot WHERE env_key = ? AND service = ? ORDER BY id DESC",
                (rs, i) -> rs.getString(1), 0, 1, env, service);
        return l.isEmpty() || !l.get(0).equals(contentHash);
    }

    /** 内容有变化就写一份快照;和上一份有差异时就是一条发布记录,有破坏性变更则记审计、发 docs.breaking。 */
    public void record(String env, String service, ApiDoc doc) {
        synchronized (lock(service)) {
            doRecord(env, service, doc);
        }
    }

    private Object lock(String service) {
        return locks.computeIfAbsent(service, k -> new Object());
    }

    private void doRecord(String env, String service, ApiDoc doc) {
        String hash = doc.contentHash();
        Latest prev = latest(env, service);
        if (prev != null && prev.hash().equals(hash)) {
            return;
        }
        ApiDoc old = prev == null ? null : ApiDoc.parse(prev.content());
        // 服务刚启动、接口还没扫描完时会返回空列表:不当作"接口全部删除",保留原来的快照
        if (old != null && doc.endpoints().isEmpty() && !old.endpoints().isEmpty()) {
            log.info("服务 {}({})返回的接口列表为空,暂不记录", service, env);
            return;
        }
        List<ApiDiff.Change> changes = old == null ? List.of()
                : IgnoreRules.apply(ApiDiff.diff(old, doc), ignoreRules(service));
        Counts n = Counts.of(changes);
        int breaking = n.breaking();
        int warning = n.warning();
        int info = n.info();
        int ignored = n.ignored();
        Owner owner = db.one("SELECT ps.project_id, p.name, ps.framework_version FROM csap_team_project_service ps"
                + " LEFT JOIN csap_team_project p ON p.id = ps.project_id WHERE ps.service = ?",
                (rs, i) -> new Owner(nl(rs, 1), rs.getString(2), rs.getString(3)), service);
        if (owner == null) {
            return; // 服务刚被删除
        }
        long now = System.currentTimeMillis();
        String docVersion = cut(doc.version(), 128);
        long id = db.insert("INSERT INTO csap_team_doc_snapshot (env_key, service, content_hash, doc_content, doc_version,"
                + " framework_version, prev_id, change_count, breaking_count, warning_count, info_count, ignored_count, changes_json,"
                + " created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", env, service, hash, doc.toSnapshot(now),
                docVersion, owner.frameworkVersion(), prev == null ? null : prev.id(), changes.size(), breaking, warning, info,
                ignored, changes.isEmpty() ? null : Json.write(changes), now);
        trim(env, service);
        if (breaking == 0) {
            return;
        }
        log.info("服务 {}({})有 {} 处破坏性变更,发布记录 #{}", service, env, breaking, id);
        audit.logAs(Actor.system(), "release.breaking").project(owner.projectId()).env(env).service(service)
                .reason("release #" + id + ": breaking " + breaking + ", warning " + warning + ", info " + info + ", ignored " + ignored)
                .save();

        Map<String, Object> release = new LinkedHashMap<>();
        release.put("id", id);
        release.put("service", service);
        release.put("docVersion", docVersion);
        release.put("previousDocVersion", prev.docVersion());
        release.put("frameworkVersion", owner.frameworkVersion());
        release.put("summary", summary(breaking, warning, info, ignored));
        // 敏感接口的差异只计数,不发到群里
        List<ApiAcl> sensitive = permissions.acls(service).stream().filter(a -> a.minRole() != null).toList();
        List<ApiDiff.Change> top = changes.stream().filter(c -> !c.ignored() && ApiDiff.BREAKING.equals(c.level()))
                .filter(c -> !HiddenEndpoints.hidden(sensitive, c.endpoint())).toList();
        release.put("changes", top.stream().limit(WEBHOOK_CHANGES).map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", c.kind());
            m.put("endpoint", c.endpoint());
            m.put("where", c.where());
            m.put("field", c.field());
            m.put("message", c.message());
            return m;
        }).toList());
        String envName = envName(env);
        String scope = String.join(" / ", java.util.stream.Stream.of(owner.projectName(), environments.multiple() ? envName : null)
                .filter(s -> s != null && !s.isEmpty()).toList());
        StringBuilder text = new StringBuilder(scope.isEmpty() ? "" : "[" + scope + "] ")
                .append("服务 ").append(service).append(" 有 ").append(breaking).append(" 处破坏性变更");
        top.stream().limit(TEXT_LINES).forEach(c -> text.append("\n- ")
                .append(cut((c.endpoint() == null ? "" : c.endpoint() + " ") + c.message(), 200)));
        if (breaking > Math.min(top.size(), TEXT_LINES)) {
            text.append("\n- …另有 ").append(breaking - Math.min(top.size(), TEXT_LINES)).append(" 处");
        }
        webhooks.fire(new WebhookEvent("docs.breaking", now, owner.projectId(), owner.projectName(), null, null, null,
                List.of(WebhookEvent.item(service, null)), text.toString(), env, envName, null, null, release));
    }

    private record Counts(int breaking, int warning, int info, int ignored) {
        static Counts of(List<ApiDiff.Change> changes) {
            int breaking = 0;
            int warning = 0;
            int info = 0;
            int ignored = 0;
            for (ApiDiff.Change c : changes) {
                if (c.ignored()) {
                    ignored++;
                } else if (ApiDiff.BREAKING.equals(c.level())) {
                    breaking++;
                } else if (ApiDiff.WARNING.equals(c.level())) {
                    warning++;
                } else {
                    info++;
                }
            }
            return new Counts(breaking, warning, info, ignored);
        }
    }

    private void trim(String env, String service) {
        int keep = Math.max(2, props.getReleases().getKeepPerService());
        List<Long> ids = db.page("SELECT id FROM csap_team_doc_snapshot WHERE env_key = ? AND service = ? ORDER BY id DESC",
                (rs, i) -> rs.getLong(1), keep, 1, env, service);
        if (!ids.isEmpty()) {
            db.update("DELETE FROM csap_team_doc_snapshot WHERE env_key = ? AND service = ? AND id <= ?", env, service, ids.get(0));
        }
    }

    /** 删除服务:快照和忽略清单一起删。 */
    public void deleteService(String service) {
        db.update("DELETE FROM csap_team_doc_snapshot WHERE service = ?", service);
        db.update("DELETE FROM csap_team_diff_ignore WHERE service = ?", service);
    }

    public void deleteEnv(String env, String service) {
        db.update("DELETE FROM csap_team_doc_snapshot WHERE env_key = ? AND service = ?", env, service);
    }

    // ---- 忽略清单 ----

    public Map<String, Object> ignore(String service) {
        Map<String, Object> m = db.one("SELECT rules_text, updated_by, updated_at FROM csap_team_diff_ignore WHERE service = ?",
                (rs, i) -> ignoreMap(service, rs.getString(1), rs.getString(2), rs.getLong(3)), service);
        return m == null ? ignoreMap(service, null, null, null) : m;
    }

    private static Map<String, Object> ignoreMap(String service, String rules, String by, Long at) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("service", service);
        m.put("rules", rules == null ? "" : rules);
        m.put("updatedBy", by);
        m.put("updatedAt", at);
        return m;
    }

    /** 重算结果:有变化的记录数,以及其中破坏性条数变了的("#12 1→0")。 */
    public record Recomputed(int updated, List<String> breakingChanged) {
    }

    /** 保存忽略清单,并按新清单重算该服务(所有环境)保留着的发布记录。不补发、不撤回通知。 */
    public Recomputed saveIgnore(String service, String rules, String by) {
        synchronized (lock(service)) {
            store(service, rules, by);
            return recompute(service, IgnoreRules.parse(rules));
        }
    }

    private void store(String service, String rules, String by) {
        long now = System.currentTimeMillis();
        String update = "UPDATE csap_team_diff_ignore SET rules_text = ?, updated_by = ?, updated_at = ? WHERE service = ?";
        if (db.update(update, rules, by, now, service) == 0) {
            try {
                db.update("INSERT INTO csap_team_diff_ignore (service, rules_text, updated_by, updated_at) VALUES (?, ?, ?, ?)",
                        service, rules, by, now);
            } catch (DuplicateKeyException e) {
                db.update(update, rules, by, now, service);
            }
        }
    }

    private record Stored(long id, int breaking, String changes) {
    }

    /** 只重打已存差异的忽略标记,不重新对比快照,所以上一份快照已清理的记录也能算。 */
    private Recomputed recompute(String service, List<IgnoreRules.Rule> rules) {
        List<Stored> rows = db.jdbc().query("SELECT id, breaking_count, changes_json FROM csap_team_doc_snapshot"
                + " WHERE service = ? AND change_count > 0 ORDER BY id", (rs, i) -> new Stored(rs.getLong(1), rs.getInt(2),
                rs.getString(3)), service);
        int updated = 0;
        List<String> breakingChanged = new ArrayList<>();
        for (Stored row : rows) {
            List<ApiDiff.Change> before = readChanges(row.changes());
            List<ApiDiff.Change> after = IgnoreRules.apply(before.stream().map(ApiDiff.Change::withoutIgnored).toList(), rules);
            if (after.equals(before)) {
                continue;
            }
            Counts n = Counts.of(after);
            db.update("UPDATE csap_team_doc_snapshot SET breaking_count = ?, warning_count = ?, info_count = ?, ignored_count = ?,"
                    + " changes_json = ? WHERE id = ?", n.breaking(), n.warning(), n.info(), n.ignored(), Json.write(after), row.id());
            updated++;
            if (n.breaking() != row.breaking()) {
                breakingChanged.add("#" + row.id() + " " + row.breaking() + "→" + n.breaking());
            }
        }
        return new Recomputed(updated, breakingChanged);
    }

    private static List<ApiDiff.Change> readChanges(String json) {
        try {
            return Json.MAPPER.readValue(json, new TypeReference<List<ApiDiff.Change>>() { });
        } catch (java.io.IOException e) {
            throw new IllegalStateException("发布记录的差异明细无法读取", e);
        }
    }

    private List<IgnoreRules.Rule> ignoreRules(String service) {
        return IgnoreRules.parse((String) ignore(service).get("rules"));
    }

    // ---- 查询 ----

    /** 时间线的查询条件;visibleProjects 为 null 表示不限制(管理员)。 */
    public record Filter(Long projectId, String env, String service, String level, Long from, Long to, Set<Long> visibleProjects,
                         Set<String> deniedServices, Map<String, List<ApiAcl>> hiddenApis) {
    }

    private static final String SELECT = "SELECT s.id, s.env_key, s.service, s.created_at, s.doc_version, s.framework_version,"
            + " s.breaking_count, s.warning_count, s.info_count, s.ignored_count, o.doc_version AS prev_doc_version,"
            + " o.framework_version AS prev_framework_version, ps.project_id, p.name AS project_name";
    private static final String FROM = " FROM csap_team_doc_snapshot s"
            + " LEFT JOIN csap_team_doc_snapshot o ON o.id = s.prev_id"
            + " LEFT JOIN csap_team_project_service ps ON ps.service = s.service"
            + " LEFT JOIN csap_team_project p ON p.id = ps.project_id";

    public Map<String, Object> list(Filter f, int page, int size) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (f.visibleProjects() != null && f.visibleProjects().isEmpty()) {
            out.put("items", List.of());
            out.put("total", 0);
            return out;
        }
        List<Object> args = new ArrayList<>();
        StringBuilder w = new StringBuilder(" WHERE s.change_count > 0");
        if (f.env() != null) {
            w.append(" AND s.env_key = ?");
            args.add(f.env());
        }
        if (f.service() != null && !f.service().isBlank()) {
            w.append(" AND s.service = ?");
            args.add(f.service());
        }
        if (f.projectId() != null) {
            w.append(" AND ps.project_id = ?");
            args.add(f.projectId());
        }
        if (ApiDiff.BREAKING.equals(f.level())) {
            w.append(" AND s.breaking_count > 0");
        } else if (ApiDiff.WARNING.equals(f.level())) {
            w.append(" AND (s.breaking_count > 0 OR s.warning_count > 0)");
        }
        if (f.from() != null) {
            w.append(" AND s.created_at >= ?");
            args.add(f.from());
        }
        if (f.to() != null) {
            w.append(" AND s.created_at <= ?");
            args.add(f.to());
        }
        if (f.visibleProjects() != null) {
            w.append(" AND ps.project_id IN (").append(String.join(", ", java.util.Collections.nCopies(f.visibleProjects().size(), "?")))
                    .append(')');
            args.addAll(f.visibleProjects());
        }
        if (!f.deniedServices().isEmpty()) {
            w.append(" AND s.service NOT IN (").append(marks(f.deniedServices().size())).append(')');
            args.addAll(f.deniedServices());
        }
        // 有看不到接口的服务:按可见差异重算级别计数,不剩差异(或不满足级别筛选)的记录整条去掉
        Map<Long, Map<String, Object>> recounted = new LinkedHashMap<>();
        List<Long> drop = new ArrayList<>();
        f.hiddenApis().forEach((service, hidden) -> recount(service, hidden, f.level(), recounted, drop));
        if (!drop.isEmpty()) {
            w.append(" AND s.id NOT IN (").append(marks(drop.size())).append(')');
            args.addAll(drop);
        }
        List<Map<String, Object>> items = db.page(SELECT + FROM + w + " ORDER BY s.created_at DESC, s.id DESC", (rs, i) -> item(rs),
                (page - 1) * size, size, args.toArray());
        items.forEach(m -> {
            Map<String, Object> s = recounted.get((Long) m.get("id"));
            if (s != null) {
                m.put("summary", s);
            }
        });
        out.put("items", items);
        out.put("total", db.count("SELECT COUNT(*)" + FROM + w, args.toArray()));
        return out;
    }

    private static String marks(int n) {
        return String.join(", ", java.util.Collections.nCopies(n, "?"));
    }

    private void recount(String service, List<ApiAcl> hidden, String level, Map<Long, Map<String, Object>> recounted,
                         List<Long> drop) {
        db.jdbc().query("SELECT id, changes_json FROM csap_team_doc_snapshot WHERE service = ? AND change_count > 0", rs -> {
            long id = rs.getLong(1);
            List<Map<String, Object>> visible = HiddenEndpoints.filter(parseChanges(rs.getString(2)), hidden);
            Map<String, Object> s = HiddenEndpoints.summary(visible);
            int breaking = (Integer) s.get(ApiDiff.BREAKING);
            boolean match = !visible.isEmpty()
                    && (!ApiDiff.BREAKING.equals(level) || breaking > 0)
                    && (!ApiDiff.WARNING.equals(level) || breaking + (Integer) s.get(ApiDiff.WARNING) > 0);
            if (match) {
                recounted.put(id, s);
            } else {
                drop.add(id);
            }
        }, service);
    }

    /** 一条发布记录(不含 changes);基线快照和没有差异的快照不算,返回 null。 */
    public Map<String, Object> get(long id) {
        return db.one(SELECT + FROM + " WHERE s.id = ? AND s.change_count > 0", (rs, i) -> item(rs), id);
    }

    public List<Map<String, Object>> changes(long id) {
        return parseChanges(db.one("SELECT changes_json FROM csap_team_doc_snapshot WHERE id = ?", (rs, i) -> rs.getString(1), id));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> parseChanges(String json) {
        List<Map<String, Object>> out = new ArrayList<>();
        com.fasterxml.jackson.databind.JsonNode n = json == null ? null : Json.read(json);
        if (n != null) {
            n.forEach(c -> out.add(Json.MAPPER.convertValue(c, LinkedHashMap.class)));
        }
        return out;
    }

    /** 记录的快照文件内容;old = 上一份。已清理时返回 null。 */
    public String snapshot(long id, boolean old) {
        String sql = old
                ? "SELECT o.doc_content FROM csap_team_doc_snapshot s JOIN csap_team_doc_snapshot o ON o.id = s.prev_id WHERE s.id = ?"
                : "SELECT doc_content FROM csap_team_doc_snapshot WHERE id = ?";
        return db.one(sql, (rs, i) -> rs.getString(1), id);
    }

    private Map<String, Object> item(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        String env = rs.getString("env_key");
        m.put("env", env);
        m.put("envName", envName(env));
        m.put("service", rs.getString("service"));
        long pid = rs.getLong("project_id");
        m.put("projectId", rs.wasNull() ? null : pid);
        m.put("projectName", rs.getString("project_name"));
        m.put("at", rs.getLong("created_at"));
        m.put("docVersion", rs.getString("doc_version"));
        m.put("previousDocVersion", rs.getString("prev_doc_version"));
        m.put("frameworkVersion", rs.getString("framework_version"));
        m.put("previousFrameworkVersion", rs.getString("prev_framework_version"));
        m.put("summary", summary(rs.getInt("breaking_count"), rs.getInt("warning_count"), rs.getInt("info_count"),
                rs.getInt("ignored_count")));
        return m;
    }

    private static Map<String, Object> summary(int breaking, int warning, int info, int ignored) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("breaking", breaking);
        m.put("warning", warning);
        m.put("info", info);
        m.put("ignored", ignored);
        return m;
    }

    private String envName(String key) {
        Env e = environments.find(key);
        return e == null ? key : e.name();
    }

    private static Long nl(ResultSet rs, int col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static String cut(String s, int max) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
