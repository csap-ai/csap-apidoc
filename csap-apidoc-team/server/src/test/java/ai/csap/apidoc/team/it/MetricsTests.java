package ai.csap.apidoc.team.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import ai.csap.apidoc.team.docs.DocsService;
import ai.csap.apidoc.team.metrics.Hist;
import ai.csap.apidoc.team.metrics.MetricsAlerts;
import ai.csap.apidoc.team.metrics.MetricsService;
import ai.csap.apidoc.team.service.ServiceService;
import ai.csap.apidoc.team.common.Json;
import ai.csap.apidoc.team.support.AbstractIT;
import ai.csap.apidoc.team.support.Api;
import ai.csap.apidoc.team.support.LocalHttp;
import com.fasterxml.jackson.databind.JsonNode;

/** 契约 team-1.6 第 4 节:上报、幂等、查询、降采样与保留、告警、权限。H2、MySQL 8、PostgreSQL 16 各跑一遍。 */
public abstract class MetricsTests extends AbstractIT {

    static final long MINUTE = 60_000L;
    static final long HOUR = 3_600_000L;
    static final long DAY = 86_400_000L;

    @DynamicPropertySource
    static void metrics(DynamicPropertyRegistry r) {
        r.add("csap.team.metrics.minute-retention-days", () -> 2);
        r.add("csap.team.metrics.hour-retention-days", () -> 10);
        r.add("csap.team.public-url", () -> "https://team.example.com");
    }

    @Autowired
    MetricsService metrics;
    @Autowired
    MetricsAlerts alerts;
    @Autowired
    DocsService docs;
    @Autowired
    ServiceService services;

    private String registerToken(Api admin, Long project) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", unique("reg"));
        body.put("scope", "REGISTER");
        body.put("projectId", project);
        Api.Resp r = admin.post("/api/v1/tokens", body);
        assertEquals(200, r.status(), r.text());
        return r.json().get("token").asText();
    }

    private static Map<String, Object> endpoint(String method, String path, long s4, long s5, long... micros) {
        Map<Integer, Long> hist = new java.util.TreeMap<>();
        long sum = 0;
        long max = 0;
        for (long v : micros) {
            hist.merge(Hist.index(v), 1L, Long::sum);
            sum += v;
            max = Math.max(max, v);
        }
        List<List<Number>> pairs = new ArrayList<>();
        hist.forEach((k, v) -> pairs.add(List.of(k, v)));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("method", method);
        m.put("path", path);
        m.put("count", micros.length);
        m.put("s4xx", s4);
        m.put("s5xx", s5);
        m.put("sumMicros", sum);
        m.put("maxMicros", max);
        m.put("hist", pairs);
        return m;
    }

    private static Map<String, Object> report(String service, long minute, Map<String, Object>... endpoints) {
        return Map.of("service", service, "instanceId", "10.0.0.1:8080", "bootId", "abcdef123456", "dropped", 0,
                "windows", List.of(Map.of("minute", minute, "endpoints", List.of(endpoints))));
    }

    private static long minuteAgo(int n) {
        return (System.currentTimeMillis() / MINUTE - n) * MINUTE;
    }

    private static JsonNode query(Api api, String qs) {
        Api.Resp r = api.get("/api/v1/metrics?" + qs);
        assertEquals(200, r.status(), r.text());
        return r.json();
    }

    private static void accepted(Api.Resp r, int accepted, int rejected) {
        assertEquals(200, r.status(), r.text());
        assertEquals(accepted, r.json().get("accepted").asInt(), r.text());
        assertEquals(rejected, r.json().get("rejected").asInt(), r.text());
    }

    @Test
    void reportIsStoredOnceAndQueried() {
        Api admin = admin();
        long project = newProject(admin, false);
        String service = newService(admin, project);
        Api client = Api.bearer(port, registerToken(admin, project));
        long minute = minuteAgo(3);
        long[] fast = new long[94];
        java.util.Arrays.fill(fast, 10_000L);
        Map<String, Object> ok = report(service, minute, endpoint("GET", "/orders/{id}", 0, 0, fast),
                endpoint("POST", "/orders", 1, 2, 200_000, 200_000, 900_000));
        accepted(client.post("/api/open/v1/metrics", ok), 2, 0);
        // 重发是覆盖,不累加
        accepted(client.post("/api/open/v1/metrics", ok), 2, 0);

        JsonNode q = query(admin, "service=" + service);
        assertEquals(97, q.at("/total/count").asLong());
        assertEquals(1, q.at("/total/s4xx").asLong());
        assertEquals(2, q.at("/total/s5xx").asLong());
        assertEquals(2 * 100.0 / 97, q.at("/total/errorRate").asDouble(), 0.001);
        assertEquals(2, q.get("endpoints").size());
        JsonNode slow = q.get("endpoints").get(1);
        assertEquals("/orders", slow.get("path").asText());
        assertEquals(900, slow.get("p99Ms").asDouble(), 900 * 0.008);
        assertEquals(200, slow.get("p50Ms").asDouble(), 200 * 0.008);
        assertEquals(1, q.get("series").size());
        assertEquals(minute, q.get("series").get(0).get("at").asLong());
        assertEquals(3, query(admin, "service=" + service + "&method=POST&path=/orders").at("/total/count").asLong());

        // 超出时间范围、直方图对不上的记录不收
        Map<String, Object> bad = endpoint("GET", "/bad", 0, 0, 5);
        bad.put("count", 2);
        accepted(client.post("/api/open/v1/metrics", report(service, minute, bad)), 0, 1);
        accepted(client.post("/api/open/v1/metrics", report(service, minuteAgo(200), endpoint("GET", "/old", 0, 0, 5))), 0, 1);
        // 没注册的服务 409;令牌项目不一致 403;OPEN_API 之外的无令牌 401
        assertEquals(409, client.post("/api/open/v1/metrics", report("nobody-" + service, minute, endpoint("GET", "/a", 0, 0, 1))).status());
        Api other = Api.bearer(port, registerToken(admin, newProject(admin, false)));
        assertEquals(403, other.post("/api/open/v1/metrics", ok).status());
        assertEquals(401, Api.bearer(port, "nope").post("/api/open/v1/metrics", ok).status());

        // 删除服务时监控数据一起删
        assertEquals(200, admin.delete("/api/v1/services/" + service).status());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM csap_team_metric_minute WHERE service = ?", Integer.class, service));
    }

    @Test
    void onlyProjectMembersSeeTheData() {
        Api admin = admin();
        long project = newProject(admin, false);
        String service = newService(admin, project);
        accepted(Api.bearer(port, registerToken(admin, project)).post("/api/open/v1/metrics",
                report(service, minuteAgo(2), endpoint("GET", "/a", 0, 0, 1000))), 1, 0);
        U viewer = newUser(admin, "MEMBER");
        U stranger = newUser(admin, "MEMBER");
        member(admin, project, viewer, "VIEWER");
        assertEquals(1, query(viewer.api(), "service=" + service).at("/total/count").asLong());
        assertEquals(0, query(stranger.api(), "service=" + service).at("/total/count").asLong());

        Map<String, Object> rule = Map.of("name", "r", "projectId", project, "metric", "P95", "threshold", 100);
        assertEquals(403, viewer.api().post("/api/v1/metrics/rules", rule).status());
        member(admin, project, viewer, "MAINTAINER");
        Api.Resp created = viewer.api().post("/api/v1/metrics/rules", rule);
        assertEquals(200, created.status(), created.text());
        assertEquals(5, created.json().get("windowMinutes").asInt());
        // 全局规则只有管理员能建
        assertEquals(403, viewer.api().post("/api/v1/metrics/rules", Map.of("name", "g", "metric", "P95", "threshold", 1)).status());
        assertEquals(403, stranger.api().delete("/api/v1/metrics/rules/" + created.json().get("id").asLong()).status());
        assertFalse(stranger.api().get("/api/v1/metrics/rules").text().contains("\"projectId\":" + project + ","));
        assertEquals(400, admin.post("/api/v1/metrics/rules", Map.of("name", "x", "metric", "ERROR_RATE", "threshold", 101)).status());
        assertEquals(200, viewer.api().delete("/api/v1/metrics/rules/" + created.json().get("id").asLong()).status());
    }

    private static Api.Resp ok(Api.Resp r) {
        assertEquals(200, r.status(), r.text());
        return r;
    }

    private static Map<String, Object> docMethod(String key, String path) {
        return Map.of("key", key, "name", key, "value", key, "paths", List.of(path), "methods", List.of("GET"));
    }

    private static List<String> paths(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.get("path").asText()));
        java.util.Collections.sort(out);
        return out;
    }

    @Test
    void serviceRolesAndSensitiveEndpointsApply() throws Exception {
        Api admin = admin();
        long project = newProject(admin, false);
        U maintainer = newUser(admin, "MEMBER");
        U developer = newUser(admin, "MEMBER");
        member(admin, project, maintainer, "MAINTAINER");
        member(admin, project, developer, "DEVELOPER");
        try (LocalHttp doc = new LocalHttp(); LocalHttp hook = new LocalHttp()) {
            doc.handler = r -> new LocalHttp.Res(200, Json.write(Map.of("data", Map.of("apiList", List.of(Map.of(
                    "name", "ex.Orders", "path", List.of("/api"),
                    "methodList", List.of(docMethod("ex.Orders.get", "/orders/{id}"), docMethod("ex.Orders.secret", "/secret/{id}"))))))));
            hook.handler = r -> new LocalHttp.Res(200, "{}");
            String service = unique("perm-metrics");
            ok(admin.post("/api/v1/services", Map.of("service", service, "baseUrl", doc.url(), "projectId", project)));
            assertTrue(docs.refresh(services.envRow(service, "default")));
            ok(admin.put("/api/v1/services/" + service + "/permissions/api",
                    Map.of("apiKey", "ex.Orders.secret", "minRole", "MAINTAINER", "rulesLocked", false)));
            ok(admin.post("/api/v1/webhooks", Map.of("projectId", project, "name", "监控", "kind", "GENERIC",
                    "url", hook.url(), "events", List.of("metrics.alert"))));

            long[] ten = new long[10];
            java.util.Arrays.fill(ten, 1000L);
            long[] five = new long[5];
            java.util.Arrays.fill(five, 9000L);
            // 敏感接口的路径变量名和文档里不一样,一样要认出来
            accepted(Api.bearer(port, registerToken(admin, project)).post("/api/open/v1/metrics", report(service, minuteAgo(2),
                    endpoint("GET", "/api/orders/{id}", 0, 10, ten), endpoint("GET", "/api/secret/{secretId}", 0, 5, five))), 2, 0);

            String qs = "service=" + service;
            assertEquals(15, query(maintainer.api(), qs).at("/total/count").asLong());
            JsonNode seen = query(developer.api(), qs);
            assertEquals(10, seen.at("/total/count").asLong(), seen.toString());
            assertEquals(List.of("/api/orders/{id}"), paths(seen.get("endpoints")));
            assertEquals(10, seen.get("series").get(0).get("count").asLong());
            assertEquals(0, query(developer.api(), qs + "&method=GET&path=" + java.net.URLEncoder.encode("/api/secret/{secretId}", java.nio.charset.StandardCharsets.UTF_8)).at("/total/count").asLong());

            long rule = ok(admin.post("/api/v1/metrics/rules", Map.of("name", "perm-rule", "projectId", project, "service", service,
                    "metric", "ERROR_RATE", "threshold", 1, "minRequests", 1))).json().get("id").asLong();
            alerts.evaluate(System.currentTimeMillis());
            String firing = "/api/v1/metrics/alerts";
            assertEquals(List.of("/api/orders/{id}", "/api/secret/{secretId}"), paths(ok(maintainer.api().get(firing)).json()));
            assertEquals(List.of("/api/orders/{id}"), paths(ok(developer.api().get(firing)).json()));

            long end = System.currentTimeMillis() + 10_000;
            while (hook.requests.isEmpty() && System.currentTimeMillis() < end) {
                Thread.sleep(50);
            }
            assertEquals(1, hook.requests.size());
            String sent = hook.requests.get(0).body();
            assertFalse(sent.contains("secret"), sent);
            assertEquals(1, Json.read(sent).at("/alert/sensitiveEndpoints").asInt(), sent);
            assertTrue(Json.read(sent).get("text").asText().contains("(敏感接口)1 个"), sent);

            // 服务级覆盖:不可见的人看不到数据、告警和规则,改规则按不存在处理
            override(admin, service, developer, "NONE");
            assertEquals(0, query(developer.api(), qs).at("/total/count").asLong());
            assertEquals(0, ok(developer.api().get(firing)).json().size());
            assertFalse(ok(developer.api().get("/api/v1/metrics/rules")).text().contains(service));
            assertEquals(404, developer.api().delete("/api/v1/metrics/rules/" + rule).status());

            // 覆盖成维护者的开发可以改这个服务的规则,但建不了整个项目的规则
            override(admin, service, developer, "MAINTAINER");
            ok(developer.api().patch("/api/v1/metrics/rules/" + rule, Map.of("threshold", 2)));
            assertEquals(403, developer.api().post("/api/v1/metrics/rules",
                    Map.of("name", "p", "projectId", project, "metric", "P95", "threshold", 1)).status());
            // 改规则的目标也要有权限:不能把服务规则放宽成项目规则
            Map<String, Object> widen = new LinkedHashMap<>();
            widen.put("service", null);
            assertEquals(403, developer.api().patch("/api/v1/metrics/rules/" + rule, widen).status());

            // 在这个服务上被降级的维护者改不了它的规则
            override(admin, service, maintainer, "DEVELOPER");
            assertEquals(403, maintainer.api().patch("/api/v1/metrics/rules/" + rule, Map.of("threshold", 3)).status());
            assertEquals(403, maintainer.api().delete("/api/v1/metrics/rules/" + rule).status());
            ok(admin.delete("/api/v1/metrics/rules/" + rule));
        }
    }

    private static Api.Resp override(Api api, String service, U user, String role) {
        return ok(api.put("/api/v1/services/" + service + "/permissions/members/" + user.id(), Map.of("role", role)));
    }

    @Test
    void hoursAreRolledUpAndExpiredDataRemoved() {
        Api admin = admin();
        long project = newProject(admin, false);
        String service = newService(admin, project);
        jdbc.update("DELETE FROM csap_team_setting WHERE name = 'metrics.rollup.until'");
        jdbc.update("DELETE FROM csap_team_metric_hour");
        long now = System.currentTimeMillis();
        long old = (now - 5 * HOUR) / HOUR * HOUR;
        // 直接写历史分钟数据(上报接口不收超过 2 小时的)
        insertMinute(service, "a#1", old + MINUTE, "0:1", 1, 1);
        insertMinute(service, "b#1", old + 2 * MINUTE, "0:2", 2, 0);
        insertMinute(service, "a#1", now - 3 * DAY, "64:1", 1, 0);
        insertMinute(service, "a#1", now - 20 * DAY, "64:1", 1, 0);

        metrics.rollupAndPurge(now);
        metrics.rollupAndPurge(now); // 重复执行结果不变
        assertEquals(3L, jdbc.queryForObject("SELECT SUM(req_count) FROM csap_team_metric_hour WHERE service = ? AND hour_at = ?",
                Long.class, service, old));
        assertEquals("0:3", jdbc.queryForObject("SELECT hist FROM csap_team_metric_hour WHERE service = ? AND hour_at = ?",
                String.class, service, old));
        // 超过分钟保留期(2 天)的分钟数据删掉,超过小时保留期(10 天)的小时数据删掉
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM csap_team_metric_minute WHERE service = ?", Integer.class, service));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM csap_team_metric_hour WHERE service = ?", Integer.class, service));

        // 长范围:汇总前用小时数据、之后用分钟数据,不重复
        insertMinute(service, "a#1", now / MINUTE * MINUTE - MINUTE, "0:4", 4, 0);
        JsonNode q = query(admin, "service=" + service + "&from=" + (now - 7 * DAY) + "&to=" + now);
        assertEquals(1 + 3 + 4, q.at("/total/count").asLong(), q.toString());
        assertEquals(HOUR, q.get("stepMillis").asLong());
        // 短范围只看分钟数据
        assertEquals(3 + 4, query(admin, "service=" + service + "&from=" + (now - 6 * HOUR) + "&to=" + now).at("/total/count").asLong());
    }

    private void insertMinute(String service, String instance, long minute, String hist, long count, long s5) {
        jdbc.update("INSERT INTO csap_team_metric_minute (env_key, service, instance_key, minute_at, endpoint_hash, method, path,"
                + " req_count, s4xx, s5xx, sum_us, max_us, hist) VALUES ('default', ?, ?, ?, ?, 'GET', '/h', ?, 0, ?, 100, 100, ?)",
                service, instance, minute / MINUTE * MINUTE, "h".repeat(64), count, s5, hist);
    }

    @Test
    void alertFiresOnceAndResolves() throws Exception {
        Api admin = admin();
        long project = newProject(admin, false);
        String service = newService(admin, project);
        Api client = Api.bearer(port, registerToken(admin, project));
        List<String> received = new CopyOnWriteArrayList<>();
        try (LocalHttp hook = new LocalHttp()) {
            hook.handler = req -> {
                received.add(req.body());
                return new LocalHttp.Res(200, "{}");
            };
            assertEquals(200, admin.post("/api/v1/webhooks", Map.of("projectId", project, "name", "监控", "kind", "GENERIC",
                    "url", hook.url(), "events", List.of("metrics.alert"))).status());
            Api.Resp rule = admin.post("/api/v1/metrics/rules", Map.of("name", "慢接口", "projectId", project, "metric", "P95",
                    "threshold", 500, "windowMinutes", 3, "minRequests", 2));
            assertEquals(200, rule.status(), rule.text());

            accepted(client.post("/api/open/v1/metrics", report(service, minuteAgo(3),
                    endpoint("GET", "/slow", 0, 0, 800_000, 800_000), endpoint("GET", "/rare", 0, 0, 900_000),
                    endpoint("GET", "/fast", 0, 0, 1_000, 1_000))), 3, 0);
            alerts.evaluate(System.currentTimeMillis());
            alerts.evaluate(System.currentTimeMillis()); // 持续超标不重复发
            await(received, 1);
            Thread.sleep(300);
            assertEquals(1, received.size(), received.toString());
            JsonNode ev = Api.MAPPER.readTree(received.get(0));
            assertEquals("metrics.alert", ev.get("event").asText());
            assertEquals("firing", ev.at("/alert/state").asText());
            assertEquals(1, ev.at("/alert/endpoints").size());
            assertEquals("/slow", ev.at("/alert/endpoints/0/path").asText());
            assertEquals("https://team.example.com/monitor?service=" + service, ev.at("/alert/url").asText());
            assertTrue(ev.get("text").asText().contains("P95 > 500 ms"), ev.get("text").asText());
            assertEquals(1, admin.get("/api/v1/metrics/alerts").json().size());

            // 大量快请求进来后恢复
            long[] many = new long[100];
            java.util.Arrays.fill(many, 1_000L);
            accepted(client.post("/api/open/v1/metrics", report(service, minuteAgo(2), endpoint("GET", "/slow", 0, 0, many))), 1, 0);
            alerts.evaluate(System.currentTimeMillis());
            await(received, 2);
            assertEquals("resolved", Api.MAPPER.readTree(received.get(1)).at("/alert/state").asText());
            assertEquals(0, admin.get("/api/v1/metrics/alerts").json().size());
            assertEquals(200, admin.delete("/api/v1/metrics/rules/" + rule.json().get("id").asLong()).status());
        }
    }

    private static void await(List<String> received, int n) throws InterruptedException {
        for (int i = 0; i < 100 && received.size() < n; i++) {
            Thread.sleep(50);
        }
        assertEquals(n, received.size(), received.toString());
    }
}
