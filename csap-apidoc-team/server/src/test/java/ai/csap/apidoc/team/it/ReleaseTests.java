package ai.csap.apidoc.team.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import ai.csap.apidoc.team.common.Json;
import ai.csap.apidoc.team.docs.DocsService;
import ai.csap.apidoc.team.release.ApiDoc;
import ai.csap.apidoc.team.service.ServiceService;
import ai.csap.apidoc.team.support.AbstractIT;
import ai.csap.apidoc.team.support.Api;
import ai.csap.apidoc.team.support.LocalHttp;
import com.fasterxml.jackson.databind.JsonNode;

/** 契约 team-1.6 第 1 节:快照、发布记录、忽略清单、docs.breaking、权限。H2、MySQL 8、PostgreSQL 16 各跑一遍。 */
public abstract class ReleaseTests extends AbstractIT {

    static final int KEEP = 4;

    /** 两个环境:dev(默认)、prod(另一套开源表前缀)。 */
    @DynamicPropertySource
    static void envs(DynamicPropertyRegistry r) {
        r.add("csap.team.environments[0].key", () -> "dev");
        r.add("csap.team.environments[0].name", () -> "开发");
        r.add("csap.team.environments[1].key", () -> "prod");
        r.add("csap.team.environments[1].name", () -> "生产");
        r.add("csap.team.environments[1].rule-table-prefix", () -> "prod_apidoc_");
        r.add("csap.team.releases.keep-per-service", () -> KEEP);
        r.add("csap.team.public-url", () -> "https://team.example.com");
    }

    @Autowired
    DocsService docs;
    @Autowired
    ServiceService services;

    /** 一个可随时改返回内容的"服务"。 */
    static final class Service implements AutoCloseable {
        final LocalHttp http = new LocalHttp();
        volatile String version = "1.0.0";
        volatile List<String> responseFields = List.of("id", "name", "remark");
        volatile long noise;
        /** 模拟刚启动、接口还没扫描出来。 */
        volatile boolean empty;

        Service() {
            http.handler = req -> new LocalHttp.Res(200, doc());
        }

        String doc() {
            List<Map<String, Object>> fields = new ArrayList<>();
            responseFields.forEach(f -> fields.add(Map.of("name", f, "dataType", "String", "description", "字段 " + f)));
            return Json.write(Map.of("code", "0", "timestamp", noise, "data", Map.of(
                    "apiInfo", Map.of("title", "订单", "version", version),
                    "apiList", empty ? List.of() : List.of(Map.of("name", "订单", "methodList", List.of(Map.of(
                            "key", "example.OrderController.get", "name", "get", "paths", List.of("/orders/{id}"),
                            "methods", List.of("GET"), "request", List.of(),
                            "response", List.of(Map.of("parameters", fields)))))))));
        }

        @Override
        public void close() {
            http.close();
        }
    }

    private void add(Api admin, String name, Service s, Long project, String env) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", name);
        body.put("baseUrl", s.http.url());
        body.put("env", env);
        if (project != null) {
            body.put("projectId", project);
        }
        Api.Resp r = admin.post("/api/v1/services", body);
        assertEquals(200, r.status(), r.text());
    }

    private void refresh(String service, String env) {
        assertTrue(docs.refresh(services.envRow(service, env)));
    }

    private int snapshots(String service, String env) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM csap_team_doc_snapshot WHERE service = ? AND env_key = ?", Integer.class,
                service, env);
    }

    private JsonNode releases(Api api, String query) {
        Api.Resp r = api.get("/api/v1/releases?size=100&" + query);
        assertEquals(200, r.status(), r.text());
        return r.json();
    }

    @Test
    void timelineAcrossServicesAndEnvironmentsWithBreakingWebhookAndAudit() throws Exception {
        Api admin = admin();
        long project = newProject(admin, true);
        String a = unique("rel-a");
        String b = unique("rel-b");
        try (Service sa = new Service(); Service sb = new Service(); LocalHttp hook = new LocalHttp()) {
            assertEquals(200, admin.post("/api/v1/webhooks", Map.of("projectId", project, "name", "告警", "kind", "GENERIC",
                    "url", hook.url() + "/h", "secret", "s3cret", "events", List.of("docs.breaking"))).status());
            add(admin, a, sa, project, "dev");
            add(admin, b, sb, project, "dev");
            refresh(a, "dev");
            refresh(b, "dev");
            assertEquals(1, snapshots(a, "dev"), "基线");
            assertEquals(0, releases(admin, "service=" + a).get("total").asInt(), "基线不是发布记录");

            sa.noise = 42;
            refresh(a, "dev");
            assertEquals(1, snapshots(a, "dev"), "只有时间戳这类内容变化不记快照");

            // a 新增字段(兼容),b 删除返回字段(破坏性),轮流改
            sa.version = "1.1.0";
            sa.responseFields = List.of("id", "name", "remark", "extra");
            refresh(a, "dev");
            Thread.sleep(5);
            sb.version = "2.0.0";
            sb.responseFields = List.of("id", "name");
            refresh(b, "dev");

            JsonNode all = releases(admin, "projectId=" + project);
            assertEquals(2, all.get("total").asInt(), all.toString());
            JsonNode first = all.get("items").get(0);
            assertEquals(b, first.get("service").asText(), "新的在前");
            assertEquals("dev", first.get("env").asText());
            assertEquals("开发", first.get("envName").asText());
            assertEquals("2.0.0", first.get("docVersion").asText());
            assertEquals("1.0.0", first.get("previousDocVersion").asText());
            assertEquals(project, first.get("projectId").asLong());
            assertEquals(1, first.get("summary").get("breaking").asInt());
            assertEquals(0, all.get("items").get(1).get("summary").get("breaking").asInt());
            assertEquals(1, releases(admin, "projectId=" + project + "&level=breaking").get("total").asInt());
            assertEquals(1, releases(admin, "projectId=" + project + "&level=warning").get("total").asInt());
            assertEquals(1, releases(admin, "service=" + a).get("total").asInt());
            assertEquals(0, releases(admin, "projectId=" + project + "&env=prod").get("total").asInt());
            assertEquals(1, admin.get("/api/v1/releases?size=1&page=2&projectId=" + project).json().get("items").size());

            long id = first.get("id").asLong();
            JsonNode one = admin.get("/api/v1/releases/" + id).json();
            JsonNode change = one.get("changes").get(0);
            assertEquals("breaking", change.get("level").asText());
            assertEquals("field.removed", change.get("kind").asText());
            assertEquals("response", change.get("where").asText());
            assertEquals("remark", change.get("field").asText());
            assertEquals("返回字段被删除:remark", change.get("message").asText());

            Api.Resp old = admin.get("/api/v1/releases/" + id + "/snapshot?side=old");
            Api.Resp now = admin.get("/api/v1/releases/" + id + "/snapshot");
            assertEquals(200, old.status(), old.text());
            assertTrue(old.header("Content-Disposition").contains("-old.snapshot.json"));
            assertEquals("csap-apidoc-snapshot/1", now.json().get("format").asText());
            assertEquals(2, ApiDoc.parse(now.text()).endpoints().get("example.OrderController.get").response().size());
            assertEquals(3, ApiDoc.parse(old.text()).endpoints().get("example.OrderController.get").response().size());

            // docs.breaking 只发一次(兼容的那次不发)
            List<LocalHttp.Req> got = hook.await(q -> "docs.breaking".equals(q.header("X-CSAP-Team-Event")), 1, 10_000);
            Thread.sleep(300);
            assertEquals(1, hook.requests.size(), "只有破坏性的那次发通知");
            assertTrue(got.get(0).header("X-CSAP-Team-Signature").startsWith("sha256="));
            JsonNode body = Json.read(got.get(0).body());
            assertEquals("docs.breaking", body.get("event").asText());
            assertEquals("dev", body.get("env").get("key").asText());
            assertEquals(project, body.get("project").get("id").asLong());
            assertEquals(b, body.get("items").get(0).get("service").asText());
            assertEquals(id, body.get("release").get("id").asLong());
            assertEquals("field.removed", body.get("release").get("changes").get(0).get("kind").asText());
            assertEquals("https://team.example.com/releases/" + id, body.get("release").get("url").asText());
            assertTrue(body.get("text").asText().contains("/ 开发] 服务 " + b + " 有 1 处破坏性变更"), body.get("text").asText());

            JsonNode audit = auditList(admin, "action=release.breaking&service=" + b);
            assertEquals(1, audit.get("total").asInt());
            assertEquals("SYSTEM", audit.get("items").get(0).get("source").asText());
            assertEquals("dev", audit.get("items").get(0).get("env").asText());
            assertTrue(admin.get("/api/v1/audit/verify").json().get("ok").asBoolean());

            // 另一个环境各自一条时间线
            add(admin, b, sb, project, "prod");
            refresh(b, "prod");
            assertEquals(1, snapshots(b, "prod"), "prod 的基线独立");
            sb.responseFields = List.of("id");
            refresh(b, "prod");
            assertEquals(1, releases(admin, "service=" + b + "&env=prod").get("total").asInt());
            assertEquals(2, releases(admin, "service=" + b).get("total").asInt(), "不带 env = 全部环境");

            // 只删 prod 地址:只删 prod 的记录;删服务:全部删除
            assertEquals(200, admin.delete("/api/v1/services/" + b + "?env=prod").status());
            assertEquals(0, snapshots(b, "prod"));
            assertEquals(2, snapshots(b, "dev"));
            assertEquals(200, admin.delete("/api/v1/services/" + b).status());
            assertEquals(0, snapshots(b, "dev"));
            assertEquals(404, admin.get("/api/v1/releases/" + id).status());
        }
    }

    @Test
    void ignoreRulesPermissionsAndRetention() throws Exception {
        Api admin = admin();
        long project = newProject(admin, true);
        String svc = unique("ign");
        U maintainer = newUser(admin, "MEMBER");
        U viewer = newUser(admin, "MEMBER");
        U outsider = newUser(admin, "MEMBER");
        member(admin, project, maintainer, "MAINTAINER");
        member(admin, project, viewer, "VIEWER");
        try (Service s = new Service(); LocalHttp hook = new LocalHttp()) {
            assertEquals(200, admin.post("/api/v1/webhooks", Map.of("projectId", project, "name", "告警", "kind", "GENERIC",
                    "url", hook.url(), "events", List.of("docs.breaking"))).status());
            add(admin, svc, s, project, "dev");
            refresh(svc, "dev");

            String path = "/api/v1/services/" + svc + "/diff-ignore";
            assertEquals("", viewer.api().get(path).json().get("rules").asText());
            assertEquals(403, viewer.api().put(path, Map.of("rules", "*")).status());
            assertEquals(404, outsider.api().get(path).status());
            assertEquals(404, outsider.api().put(path, Map.of("rules", "*")).status());
            Api.Resp bad = maintainer.api().put(path, Map.of("rules", "ok\na b c d"));
            assertEquals(400, bad.status());
            assertTrue(bad.json().get("message").asText().contains("第 2 行"), bad.text());
            assertEquals(400, maintainer.api().put(path, Map.of()).status());
            String rules = "# 旧字段下线\n*  field.removed  rem*\n";
            assertEquals(200, maintainer.api().put(path, Map.of("rules", "*")).status());
            Api.Resp saved = maintainer.api().put(path, Map.of("rules", rules));
            assertEquals(200, saved.status(), saved.text());
            assertEquals(maintainer.username(), saved.json().get("updatedBy").asText());
            assertEquals(2, auditList(admin, "action=diff_ignore.update&service=" + svc).get("total").asInt());

            s.responseFields = List.of("id", "name");
            refresh(svc, "dev");
            JsonNode items = releases(viewer.api(), "service=" + svc).get("items");
            assertEquals(1, items.size());
            assertEquals(0, items.get(0).get("summary").get("breaking").asInt());
            assertEquals(1, items.get(0).get("summary").get("ignored").asInt());
            long id = items.get(0).get("id").asLong();
            assertTrue(viewer.api().get("/api/v1/releases/" + id).json().get("changes").get(0).get("ignored").asBoolean());
            Thread.sleep(300);
            assertEquals(0, hook.requests.size(), "忽略的变更不通知");
            assertEquals(0, auditList(admin, "action=release.breaking&service=" + svc).get("total").asInt());

            // 非成员看不到
            assertEquals(0, releases(outsider.api(), "service=" + svc).get("total").asInt());
            assertEquals(0, releases(outsider.api(), "").get("total").asInt());
            assertEquals(404, outsider.api().get("/api/v1/releases/" + id).status());
            assertEquals(404, outsider.api().get("/api/v1/releases/" + id + "/snapshot").status());
            assertEquals(401, new Api(port).get("/api/v1/releases").status());

            // 超过保留数,最早的快照被清理;记录还在,但上一份快照可能已经没有了
            for (int i = 0; i < KEEP + 2; i++) {
                s.responseFields = List.of("id", "name", "f" + i);
                refresh(svc, "dev");
            }
            assertEquals(KEEP, snapshots(svc, "dev"));
            JsonNode after = releases(admin, "service=" + svc);
            assertEquals(KEEP, after.get("total").asInt());
            long oldest = after.get("items").get(KEEP - 1).get("id").asLong();
            assertEquals(404, admin.get("/api/v1/releases/" + oldest + "/snapshot?side=old").status());
            assertEquals(400, admin.get("/api/v1/releases/" + oldest + "/snapshot?side=x").status());
        }
    }

    @Test
    void emptyEndpointListDoesNotReplaceANonEmptySnapshot() throws Exception {
        Api admin = admin();
        long project = newProject(admin, true);
        String svc = unique("empty");
        try (Service s = new Service(); LocalHttp hook = new LocalHttp()) {
            assertEquals(200, admin.post("/api/v1/webhooks", Map.of("projectId", project, "name", "告警", "kind", "GENERIC",
                    "url", hook.url(), "events", List.of("docs.breaking"))).status());
            add(admin, svc, s, project, "dev");
            refresh(svc, "dev");

            s.empty = true;
            refresh(svc, "dev");
            assertEquals(1, snapshots(svc, "dev"), "空列表不覆盖快照");
            assertEquals(0, releases(admin, "service=" + svc).get("total").asInt());
            assertEquals(0, auditList(admin, "action=release.breaking&service=" + svc).get("total").asInt());

            s.empty = false;
            refresh(svc, "dev");
            assertEquals(1, snapshots(svc, "dev"), "启动完成后和原快照相同");
            Thread.sleep(300);
            assertEquals(0, hook.requests.size());

            // 空列表之后的真实变化仍和空之前的快照比
            s.empty = true;
            refresh(svc, "dev");
            s.empty = false;
            s.responseFields = List.of("id", "name");
            refresh(svc, "dev");
            JsonNode items = releases(admin, "service=" + svc).get("items");
            assertEquals(1, items.size());
            assertEquals(1, items.get(0).get("summary").get("breaking").asInt());
            assertEquals(0, items.get(0).get("summary").get("info").asInt());
        }
    }

    @Test
    void changingIgnoreRulesRecomputesExistingReleasesWithoutNotifyingAgain() throws Exception {
        Api admin = admin();
        long project = newProject(admin, true);
        String svc = unique("recalc");
        try (Service s = new Service(); LocalHttp hook = new LocalHttp()) {
            assertEquals(200, admin.post("/api/v1/webhooks", Map.of("projectId", project, "name", "告警", "kind", "GENERIC",
                    "url", hook.url(), "events", List.of("docs.breaking"))).status());
            add(admin, svc, s, project, "dev");
            add(admin, svc, s, project, "prod");
            refresh(svc, "dev");
            refresh(svc, "prod");
            // dev 两条(删 remark、删 name),prod 一条(两个一起删)
            s.responseFields = List.of("id", "name");
            refresh(svc, "dev");
            s.responseFields = List.of("id");
            refresh(svc, "dev");
            refresh(svc, "prod");
            assertEquals(3, releases(admin, "service=" + svc + "&level=breaking").get("total").asInt());
            hook.await(q -> "docs.breaking".equals(q.header("X-CSAP-Team-Event")), 3, 10_000);

            String path = "/api/v1/services/" + svc + "/diff-ignore";
            assertEquals(200, admin.put(path, Map.of("rules", "* field.removed remark")).status());
            assertEquals(1, releases(admin, "service=" + svc + "&env=dev&level=breaking").get("total").asInt());
            JsonNode dev = releases(admin, "service=" + svc + "&env=dev").get("items");
            assertEquals(2, dev.size(), "全部忽略的记录仍在时间线里");
            assertEquals(0, dev.get(1).get("summary").get("breaking").asInt());
            assertEquals(1, dev.get(1).get("summary").get("ignored").asInt());
            long older = dev.get(1).get("id").asLong();
            assertTrue(admin.get("/api/v1/releases/" + older).json().get("changes").get(0).get("ignored").asBoolean());
            JsonNode prod = releases(admin, "service=" + svc + "&env=prod").get("items").get(0);
            assertEquals(1, prod.get("summary").get("breaking").asInt());
            assertEquals(1, prod.get("summary").get("ignored").asInt());

            JsonNode entry = auditList(admin, "action=diff_ignore.update&service=" + svc).get("items").get(0);
            assertTrue(entry.get("reason").asText().startsWith("重算发布记录 2 条"), entry.toString());
            assertTrue(entry.get("reason").asText().contains("#" + older + " 1→0"), entry.toString());

            // 清空清单:恢复为破坏性
            assertEquals(200, admin.put(path, Map.of("rules", "")).status());
            assertEquals(3, releases(admin, "service=" + svc + "&level=breaking").get("total").asInt());
            assertNull(admin.get("/api/v1/releases/" + older).json().get("changes").get(0).get("ignored"));

            Thread.sleep(300);
            assertEquals(3, hook.requests.size(), "重算不补发通知");
            assertEquals(3, auditList(admin, "action=release.breaking&service=" + svc).get("total").asInt(), "历史审计不改");
            assertTrue(admin.get("/api/v1/audit/verify").json().get("ok").asBoolean());
        }
    }

    @Test
    void instancesWithDifferentDocsAreNotRecordedUntilTheyAgree() {
        Api admin = admin();
        Api.Resp t = admin.post("/api/v1/tokens", Map.of("name", unique("tok"), "scope", "REGISTER"));
        Api register = Api.bearer(port, t.json().get("token").asText());
        String svc = unique("roll");
        try (Service one = new Service(); Service two = new Service()) {
            Runnable heartbeat1 = () -> assertEquals(200, register.post("/api/open/v1/services/register", instance(svc, "1", one)).status());
            Runnable heartbeat2 = () -> assertEquals(200, register.post("/api/open/v1/services/register", instance(svc, "2", two)).status());
            heartbeat1.run();
            refresh(svc, "dev");
            assertEquals(1, snapshots(svc, "dev"));

            // 滚动发布:实例 2 已是新版本,实例 1 还是旧的
            two.responseFields = List.of("id");
            heartbeat2.run();
            refresh(svc, "dev");
            assertEquals(1, snapshots(svc, "dev"), "实例不一致时不记录");

            one.responseFields = List.of("id");
            refresh(svc, "dev");
            assertEquals(2, snapshots(svc, "dev"));
            // 未分配项目:只有管理员能看到
            assertEquals(1, releases(admin, "service=" + svc).get("total").asInt());
            U member = newUser(admin, "MEMBER");
            assertEquals(0, releases(member.api(), "service=" + svc).get("total").asInt());
            assertNotNull(releases(admin, "service=" + svc).get("items").get(0).get("projectId"));
        }
    }

    private static Map<String, Object> instance(String service, String id, Service s) {
        return Map.of("service", service, "instanceId", id, "baseUrl", s.http.url(), "docPath", "/csap/apidoc", "language", "go",
                "frameworkVersion", "1.6.0");
    }
}
