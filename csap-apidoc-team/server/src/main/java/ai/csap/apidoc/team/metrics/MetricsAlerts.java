package ai.csap.apidoc.team.metrics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import ai.csap.apidoc.team.perm.ApiAcl;
import ai.csap.apidoc.team.perm.Permissions;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.env.Env;
import ai.csap.apidoc.team.env.Environments;
import ai.csap.apidoc.team.service.ServiceService;
import ai.csap.apidoc.team.webhook.WebhookEvent;
import ai.csap.apidoc.team.webhook.WebhookService;

/** 阈值告警(契约 team-1.6 4.4):按接口判断,进入告警和恢复各发一次 Webhook {@code metrics.alert}。 */
@Service
public class MetricsAlerts {

    private static final Logger log = LoggerFactory.getLogger(MetricsAlerts.class);
    private static final int MAX_ENDPOINTS = 20;
    private static final int TEXT_LINES = 5;

    public static final String ERROR_RATE = "ERROR_RATE";
    public static final String P95 = "P95";
    public static final String P99 = "P99";

    public record Rule(long id, String name, Long projectId, String service, String env, String metric, double threshold,
                       int windowMinutes, int minRequests, boolean enabled, String createdBy, long createdAt, long updatedAt) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("projectId", projectId);
            m.put("service", service);
            m.put("env", env);
            m.put("metric", metric);
            m.put("threshold", threshold);
            m.put("windowMinutes", windowMinutes);
            m.put("minRequests", minRequests);
            m.put("enabled", enabled);
            m.put("createdBy", createdBy);
            m.put("createdAt", createdAt);
            m.put("updatedAt", updatedAt);
            return m;
        }
    }

    static final String COLS = "id, name, project_id, service, env_key, metric, threshold_value, window_minutes, min_requests,"
            + " enabled, created_by, created_at, updated_at";

    static Rule map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        long pid = rs.getLong("project_id");
        Long project = rs.wasNull() ? null : pid;
        return new Rule(rs.getLong("id"), rs.getString("name"), project, rs.getString("service"), rs.getString("env_key"),
                rs.getString("metric"), rs.getDouble("threshold_value"), rs.getInt("window_minutes"), rs.getInt("min_requests"),
                rs.getInt("enabled") == 1, rs.getString("created_by"), rs.getLong("created_at"), rs.getLong("updated_at"));
    }

    private final Db db;
    private final MetricsService metrics;
    private final ServiceService services;
    private final Environments environments;
    private final WebhookService webhooks;
    private final Permissions permissions;

    public MetricsAlerts(Db db, MetricsService metrics, ServiceService services, Environments environments,
                         WebhookService webhooks, Permissions permissions) {
        this.permissions = permissions;
        this.db = db;
        this.metrics = metrics;
        this.services = services;
        this.environments = environments;
        this.webhooks = webhooks;
    }

    public List<Rule> rules() {
        return db.query("SELECT " + COLS + " FROM csap_team_metric_rule ORDER BY id", MetricsAlerts::map);
    }

    public Rule rule(long id) {
        return db.one("SELECT " + COLS + " FROM csap_team_metric_rule WHERE id = ?", MetricsAlerts::map, id);
    }

    private record Key(String env, String service, String hash) {
    }

    private record Hit(String method, String path, double value, long requests) {
    }

    private record Group(String env, String service, boolean firing) {
    }

    /** 看最近 windowMinutes 个完整分钟,留一分钟给上报。 */
    public synchronized void evaluate(long now) {
        long end = Math.floorDiv(now, MetricsService.MINUTE) * MetricsService.MINUTE - MetricsService.MINUTE;
        for (Rule r : rules()) {
            if (!r.enabled()) {
                continue;
            }
            try {
                evaluate(r, end - r.windowMinutes() * MetricsService.MINUTE, end, now);
            } catch (RuntimeException e) {
                log.warn("告警规则 #{} 评估失败: {}", r.id(), e.getMessage());
            }
        }
    }

    private void evaluate(Rule r, long from, long to, long now) {
        Map<String, ServiceService.Row> scope = new LinkedHashMap<>();
        for (ServiceService.Row s : services.all()) {
            if ((r.projectId() == null || r.projectId().equals(s.projectId())) && (r.service() == null || r.service().equals(s.service()))) {
                scope.put(s.service(), s);
            }
        }
        Map<Key, Agg> data = new LinkedHashMap<>();
        Map<Key, String[]> names = new LinkedHashMap<>();
        metrics.scan(new MetricsService.Query(new ArrayList<>(scope.keySet()), r.env(), null, null, from, to, Map.of()),
                "csap_team_metric_minute", "minute_at", from, to, (RowCallbackHandler) rs -> {
                    Key k = new Key(rs.getString("env_key"), rs.getString("service"), rs.getString("endpoint_hash"));
                    names.putIfAbsent(k, new String[] {rs.getString("method"), rs.getString("path")});
                    data.computeIfAbsent(k, x -> new Agg()).add(rs);
                });
        Map<Key, String[]> firing = new LinkedHashMap<>();
        db.jdbc().query("SELECT env_key, service, endpoint_hash, method, path FROM csap_team_metric_alert WHERE rule_id = ?",
                (RowCallbackHandler) rs -> firing.put(new Key(rs.getString(1), rs.getString(2), rs.getString(3)),
                        new String[] {rs.getString(4), rs.getString(5)}), r.id());

        Map<Group, List<Hit>> events = new LinkedHashMap<>();
        data.forEach((k, a) -> {
            if (a.count < r.minRequests()) {
                return;
            }
            double value = Agg.round(ERROR_RATE.equals(r.metric()) ? a.errorRate() : a.percentileMs(P95.equals(r.metric()) ? 0.95 : 0.99));
            boolean over = value > r.threshold();
            boolean was = firing.containsKey(k);
            String[] n = names.get(k);
            if (over && !was) {
                db.update("INSERT INTO csap_team_metric_alert (rule_id, env_key, service, endpoint_hash, method, path, value_now,"
                        + " since_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", r.id(), k.env(), k.service(), k.hash(), n[0], n[1], value, now);
            } else if (over) {
                db.update("UPDATE csap_team_metric_alert SET value_now = ? WHERE rule_id = ? AND env_key = ? AND service = ?"
                        + " AND endpoint_hash = ?", value, r.id(), k.env(), k.service(), k.hash());
            } else if (was) {
                clear(r.id(), k);
            }
            if (over != was) {
                events.computeIfAbsent(new Group(k.env(), k.service(), over), g -> new ArrayList<>())
                        .add(new Hit(n[0], n[1], value, a.count));
            }
        });
        // 窗口内完全没有请求:静默清除
        for (Key k : firing.keySet()) {
            if (!data.containsKey(k)) {
                clear(r.id(), k);
            }
        }
        events.forEach((g, hits) -> fire(r, g, hits, scope.get(g.service()), now));
    }

    private void clear(long ruleId, Key k) {
        db.update("DELETE FROM csap_team_metric_alert WHERE rule_id = ? AND env_key = ? AND service = ? AND endpoint_hash = ?",
                ruleId, k.env(), k.service(), k.hash());
    }

    private void fire(Rule r, Group g, List<Hit> hits, ServiceService.Row service, long now) {
        String projectName = service.projectId() == null ? null
                : db.one("SELECT name FROM csap_team_project WHERE id = ?", (rs, i) -> rs.getString(1), service.projectId());
        Env env = environments.find(g.env());
        String envName = env == null ? g.env() : env.name();
        boolean errorRate = ERROR_RATE.equals(r.metric());
        String unit = errorRate ? "%" : " ms";
        String metricName = errorRate ? "错误率" : r.metric();
        // Webhook 不按接收人过滤:敏感接口只计数,不写方法和路径(契约 team-1.6 第 2.3 节)
        List<ApiAcl> sensitive = permissions.acls(g.service()).stream().filter(a -> a.minRole() != null).toList();
        List<Hit> sorted = new ArrayList<>(hits);
        sorted.removeIf(h -> SensitiveEndpoints.matches(sensitive, h.method(), h.path()));
        int masked = hits.size() - sorted.size();
        sorted.sort((a, b) -> Double.compare(b.value(), a.value()));

        String scope = String.join(" / ", java.util.stream.Stream.of(projectName, environments.multiple() ? envName : null)
                .filter(s -> s != null && !s.isEmpty()).toList());
        StringBuilder text = new StringBuilder(scope.isEmpty() ? "" : "[" + scope + "] ")
                .append("服务 ").append(g.service()).append(g.firing() ? " 告警:" : " 恢复:").append(r.name())
                .append('(').append(metricName).append(" > ").append(number(r.threshold())).append(unit).append(')');
        sorted.stream().limit(TEXT_LINES).forEach(h -> text.append("\n- ").append(h.method()).append(' ').append(h.path())
                .append(":").append(number(h.value())).append(unit).append(",").append(h.requests()).append(" 次请求"));
        if (sorted.size() > TEXT_LINES) {
            text.append("\n- …另有 ").append(sorted.size() - TEXT_LINES).append(" 个接口");
        }
        if (masked > 0) {
            text.append("\n- (敏感接口)").append(masked).append(" 个");
        }

        Map<String, Object> alert = new LinkedHashMap<>();
        alert.put("state", g.firing() ? "firing" : "resolved");
        alert.put("ruleId", r.id());
        alert.put("ruleName", r.name());
        alert.put("metric", r.metric());
        alert.put("threshold", r.threshold());
        alert.put("windowMinutes", r.windowMinutes());
        alert.put("endpoints", sorted.stream().limit(MAX_ENDPOINTS).map(h -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("method", h.method());
            m.put("path", h.path());
            m.put("value", h.value());
            m.put("requests", h.requests());
            return m;
        }).toList());
        alert.put("sensitiveEndpoints", masked);
        webhooks.fire(new WebhookEvent("metrics.alert", now, service.projectId(), projectName, null, null, null,
                List.of(WebhookEvent.item(g.service(), null)), text.toString(), g.env(), envName, null, null, null, alert));
    }

    private static String number(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(Math.round(v * 10) / 10.0);
    }
}
