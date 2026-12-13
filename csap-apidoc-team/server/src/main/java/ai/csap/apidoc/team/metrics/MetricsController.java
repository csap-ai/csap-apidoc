package ai.csap.apidoc.team.metrics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import ai.csap.apidoc.team.perm.ApiAcl;
import ai.csap.apidoc.team.perm.Scope;
import ai.csap.apidoc.team.audit.AuditService;
import ai.csap.apidoc.team.auth.Access;
import ai.csap.apidoc.team.auth.Role;
import ai.csap.apidoc.team.auth.SessionUser;
import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.common.Json;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.env.Environments;
import ai.csap.apidoc.team.service.ServiceService;

/** 接口监控的控制台接口:数据查询、告警规则。按服务当前所属项目判断权限。 */
@RestController
@RequestMapping("/api/v1/metrics")
public class MetricsController {

    private static final Set<String> METRICS = Set.of(MetricsAlerts.ERROR_RATE, MetricsAlerts.P95, MetricsAlerts.P99);
    private static final long MAX_RANGE_DAYS = 90;

    private final MetricsService metrics;
    private final MetricsAlerts alerts;
    private final ServiceService services;
    private final Access access;
    private final AuditService audit;
    private final Environments environments;
    private final Db db;

    public MetricsController(MetricsService metrics, MetricsAlerts alerts, ServiceService services, Access access,
                             AuditService audit, Environments environments, Db db) {
        this.metrics = metrics;
        this.alerts = alerts;
        this.services = services;
        this.access = access;
        this.audit = audit;
        this.environments = environments;
        this.db = db;
    }

    @GetMapping
    public Map<String, Object> query(@RequestParam(required = false) String env, @RequestParam(required = false) Long projectId,
                                     @RequestParam(required = false) String service, @RequestParam(required = false) String method,
                                     @RequestParam(required = false) String path, @RequestParam(required = false) Long from,
                                     @RequestParam(required = false) Long to) {
        Scope scope = access.scope();
        long now = System.currentTimeMillis();
        long end = to == null ? now : to;
        long start = from == null ? end - MetricsService.HOUR : from;
        long maxRange = Math.max(MAX_RANGE_DAYS * MetricsService.DAY, metrics.hourRetention());
        if (start >= end || end - start > maxRange) {
            throw ApiException.validation("时间范围无效(最长 " + maxRange / MetricsService.DAY + " 天)");
        }
        String envKey = env == null || env.isBlank() ? null : environments.require(env).key();
        List<String> names = new ArrayList<>();
        for (ServiceService.Row r : services.all()) {
            if (scope.canView(r.service()) && (projectId == null || projectId.equals(r.projectId())) && (service == null || service.equals(r.service()))) {
                names.add(r.service());
            }
        }
        return metrics.query(new MetricsService.Query(names, envKey, method, path, start, end, scope.hiddenByService()), now);
    }

    @GetMapping("/rules")
    public List<Map<String, Object>> rules() {
        SessionUser u = access.user();
        Set<Long> visible = access.projectsWith(u, Role.VIEWER);
        Scope scope = access.scope(u);
        return alerts.rules().stream()
                .filter(r -> visible == null || r.projectId() == null || visible.contains(r.projectId()))
                // 指定了服务的规则,看不到那个服务的人也看不到规则
                .filter(r -> r.service() == null || scope.admin() || scope.canView(r.service()))
                .map(MetricsAlerts.Rule::toMap).toList();
    }

    @GetMapping("/alerts")
    public List<Map<String, Object>> firing() {
        Scope scope = access.scope();
        Map<String, List<ApiAcl>> hidden = scope.hiddenByService();
        return db.query("SELECT a.rule_id, r.name, r.metric, r.threshold_value, a.env_key, a.service, a.method, a.path, a.value_now,"
                + " a.since_at FROM csap_team_metric_alert a JOIN csap_team_metric_rule r ON r.id = a.rule_id ORDER BY a.since_at DESC",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("ruleId", rs.getLong(1));
                    m.put("ruleName", rs.getString(2));
                    m.put("metric", rs.getString(3));
                    m.put("threshold", rs.getDouble(4));
                    m.put("env", rs.getString(5));
                    m.put("service", rs.getString(6));
                    m.put("method", rs.getString(7));
                    m.put("path", rs.getString(8));
                    m.put("value", rs.getDouble(9));
                    m.put("since", rs.getLong(10));
                    return m;
                }).stream()
                .filter(m -> scope.admin() || scope.canView((String) m.get("service")))
                .filter(m -> !SensitiveEndpoints.matches(hidden.getOrDefault((String) m.get("service"), List.of()),
                        (String) m.get("method"), (String) m.get("path")))
                .toList();
    }

    @PostMapping("/rules")
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        SessionUser u = access.user();
        MetricsAlerts.Rule r = read(body, null);
        requireManage(r);
        check(r);
        long now = System.currentTimeMillis();
        long id = db.insert("INSERT INTO csap_team_metric_rule (name, project_id, service, env_key, metric, threshold_value,"
                + " window_minutes, min_requests, enabled, created_by, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", r.name(), r.projectId(), r.service(), r.env(), r.metric(),
                r.threshold(), r.windowMinutes(), r.minRequests(), r.enabled() ? 1 : 0, u.username(), now, now);
        Map<String, Object> saved = alerts.rule(id).toMap();
        audit.log("metric_rule.create").project(r.projectId()).service(r.service()).reason(r.name()).after(Json.write(saved)).save();
        return saved;
    }

    @PatchMapping("/rules/{id}")
    public Map<String, Object> update(@PathVariable long id, @RequestBody Map<String, Object> body) {
        MetricsAlerts.Rule old = load(id);
        MetricsAlerts.Rule r = read(body, old);
        requireManage(r);
        check(r);
        db.update("UPDATE csap_team_metric_rule SET name = ?, project_id = ?, service = ?, env_key = ?, metric = ?,"
                + " threshold_value = ?, window_minutes = ?, min_requests = ?, enabled = ?, updated_at = ? WHERE id = ?",
                r.name(), r.projectId(), r.service(), r.env(), r.metric(), r.threshold(), r.windowMinutes(), r.minRequests(),
                r.enabled() ? 1 : 0, System.currentTimeMillis(), id);
        // 停用或改了判断条件:原来的告警状态不再有意义
        boolean sameCondition = old.metric().equals(r.metric()) && old.threshold() == r.threshold()
                && java.util.Objects.equals(old.service(), r.service()) && java.util.Objects.equals(old.env(), r.env())
                && java.util.Objects.equals(old.projectId(), r.projectId()) && old.windowMinutes() == r.windowMinutes();
        if (!r.enabled() || !sameCondition) {
            db.update("DELETE FROM csap_team_metric_alert WHERE rule_id = ?", id);
        }
        Map<String, Object> saved = alerts.rule(id).toMap();
        audit.log("metric_rule.update").project(r.projectId()).service(r.service()).reason(r.name())
                .before(Json.write(old.toMap())).after(Json.write(saved)).save();
        return saved;
    }

    @DeleteMapping("/rules/{id}")
    public Map<String, Object> delete(@PathVariable long id) {
        MetricsAlerts.Rule r = load(id);
        db.inTx(() -> {
            db.update("DELETE FROM csap_team_metric_alert WHERE rule_id = ?", id);
            db.update("DELETE FROM csap_team_metric_rule WHERE id = ?", id);
        });
        audit.log("metric_rule.delete").project(r.projectId()).service(r.service()).reason(r.name()).before(Json.write(r.toMap())).save();
        return new LinkedHashMap<>();
    }

    private MetricsAlerts.Rule load(long id) {
        access.user();
        MetricsAlerts.Rule r = alerts.rule(id);
        if (r == null) {
            throw ApiException.notFound("告警规则不存在");
        }
        requireManage(r);
        return r;
    }

    /**
     * 全局规则只有管理员能改;项目规则要项目维护者。指定了服务的规则按对这个服务的有效角色判断
     * (看不到返回 NOT_FOUND,不是维护者返回 FORBIDDEN)。
     */
    private void requireManage(MetricsAlerts.Rule r) {
        if (r.projectId() == null) {
            access.admin();
        } else if (r.service() == null) {
            access.requireRole(r.projectId(), Role.MAINTAINER);
        } else {
            access.requireServiceRole(r.service(), Role.MAINTAINER);
        }
    }

    private void check(MetricsAlerts.Rule r) {
        if (r.projectId() != null && db.count("SELECT COUNT(*) FROM csap_team_project WHERE id = ?", r.projectId()) == 0) {
            throw ApiException.validation("项目不存在");
        }
        if (r.service() != null) {
            ServiceService.Row s = services.get(r.service());
            if (s == null || (r.projectId() != null && !r.projectId().equals(s.projectId()))) {
                throw ApiException.validation("服务不存在或不属于该项目");
            }
        }
    }

    /** 请求体叠加在原规则上(新建时原规则为 null,缺省:5 分钟、20 次、启用)。 */
    private MetricsAlerts.Rule read(Map<String, Object> b, MetricsAlerts.Rule old) {
        String name = b.containsKey("name") ? str(b.get("name")) : old == null ? null : old.name();
        if (name == null || name.isBlank() || name.trim().length() > 128) {
            throw ApiException.validation("name 不能为空且不超过 128 字");
        }
        Long projectId = b.containsKey("projectId") ? b.get("projectId") instanceof Number n ? n.longValue() : null
                : old == null ? null : old.projectId();
        String service = b.containsKey("service") ? blankToNull(str(b.get("service"))) : old == null ? null : old.service();
        String env = b.containsKey("env") ? blankToNull(str(b.get("env"))) : old == null ? null : old.env();
        if (env != null) {
            env = environments.require(env).key();
        }
        String metric = b.containsKey("metric") ? str(b.get("metric")) : old == null ? null : old.metric();
        if (metric == null || !METRICS.contains(metric)) {
            throw ApiException.validation("metric 只能是 ERROR_RATE / P95 / P99");
        }
        double threshold = b.containsKey("threshold") ? b.get("threshold") instanceof Number n ? n.doubleValue() : -1
                : old == null ? -1 : old.threshold();
        double max = MetricsAlerts.ERROR_RATE.equals(metric) ? 100 : 3_600_000;
        if (!(threshold >= 0 && threshold <= max)) {
            throw ApiException.validation("threshold 必须在 0 到 " + (long) max + " 之间");
        }
        int window = integer(b, "windowMinutes", old == null ? 5 : old.windowMinutes(), 1, 60);
        int min = integer(b, "minRequests", old == null ? 20 : old.minRequests(), 1, 1_000_000);
        boolean enabled = b.containsKey("enabled") ? Boolean.TRUE.equals(b.get("enabled")) : old == null || old.enabled();
        return new MetricsAlerts.Rule(old == null ? 0 : old.id(), name.trim(), projectId, service, env, metric, threshold, window,
                min, enabled, old == null ? null : old.createdBy(), 0, 0);
    }

    private static int integer(Map<String, Object> b, String key, int fallback, int min, int max) {
        if (!b.containsKey(key)) {
            return fallback;
        }
        if (!(b.get(key) instanceof Number n) || n.intValue() < min || n.intValue() > max) {
            throw ApiException.validation(key + " 必须在 " + min + " 到 " + max + " 之间");
        }
        return n.intValue();
    }

    private static String str(Object v) {
        return v instanceof String s ? s : null;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
