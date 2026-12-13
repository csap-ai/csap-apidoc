package ai.csap.apidoc.team.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import ai.csap.apidoc.team.audit.McpAuditService;
import ai.csap.apidoc.team.common.Json;
import ai.csap.apidoc.team.docs.DocsService;
import ai.csap.apidoc.team.service.ServiceService;
import ai.csap.apidoc.team.support.AbstractIT;
import ai.csap.apidoc.team.support.Api;
import ai.csap.apidoc.team.support.LocalHttp;
import com.fasterxml.jackson.databind.JsonNode;

/** 契约 team-1.6 第 2 节:权限矩阵逐项。H2、MySQL 8、PostgreSQL 16 各跑一遍。 */
public abstract class PermissionTests extends AbstractIT {

    /** 普通接口、敏感接口、要锁定的接口。 */
    static final String GET = "ex.OrderController.get";
    static final String SECRET = "ex.OrderController.secret";
    static final String PAY = "ex.OrderController.pay";

    @Autowired
    DocsService docs;
    @Autowired
    ServiceService services;
    @Autowired
    McpAuditService mcp;

    /** 一个有三个接口的"服务",字段可改。 */
    static final class Fake implements AutoCloseable {
        final LocalHttp http = new LocalHttp();
        volatile List<String> fields = List.of("id", "amount");

        Fake() {
            http.handler = req -> new LocalHttp.Res(200, doc());
        }

        private Map<String, Object> method(String key, String title, String verb, String path, String prefix) {
            List<Map<String, Object>> fs = new ArrayList<>();
            fields.forEach(f -> fs.add(Map.of("name", prefix + f, "dataType", "String", "description", "字段" + prefix + f)));
            return Map.of("key", key, "name", title, "value", title, "paths", List.of(path), "methods", List.of(verb),
                    "request", List.of(), "response", List.of(Map.of("parameters", fs)));
        }

        String doc() {
            return Json.write(Map.of("code", "0", "data", Map.of(
                    "apiInfo", Map.of("title", "订单", "version", "1.0.0"),
                    "apiList", List.of(Map.of("name", "ex.OrderController", "value", "订单", "path", List.of("/api"),
                            "methodList", List.of(method(GET, "查订单", "GET", "/orders/{id}", ""),
                                    method(SECRET, "机密结算", "GET", "/secret/{id}", "secret"),
                                    method(PAY, "支付订单", "POST", "/pay", "pay")))))));
        }

        @Override
        public void close() {
            http.close();
        }
    }

    /** 项目里:维护者、开发、只读;两个服务 a、b。 */
    final class World implements AutoCloseable {
        final Api admin = admin();
        final long project = newProject(admin, false);
        final U maintainer = newUser(admin, "MEMBER");
        final U developer = newUser(admin, "MEMBER");
        final U viewer = newUser(admin, "MEMBER");
        final Fake fa = new Fake();
        final Fake fb = new Fake();
        final String a = unique("perm-a");
        final String b = unique("perm-b");

        World() {
            member(admin, project, maintainer, "MAINTAINER");
            member(admin, project, developer, "DEVELOPER");
            member(admin, project, viewer, "VIEWER");
            add(a, fa);
            add(b, fb);
        }

        private void add(String name, Fake f) {
            Api.Resp r = admin.post("/api/v1/services", Map.of("service", name, "baseUrl", f.http.url(), "projectId", project));
            assertEquals(200, r.status(), r.text());
            refresh(name);
        }

        @Override
        public void close() {
            fa.close();
            fb.close();
        }
    }

    void refresh(String service) {
        assertTrue(docs.refresh(services.envRow(service, "default")));
    }

    static Api.Resp override(Api api, String service, U user, String role) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("role", role);
        return api.put("/api/v1/services/" + service + "/permissions/members/" + user.id(), body);
    }

    static Api.Resp mark(Api api, String service, String key, String minRole, boolean locked) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("apiKey", key);
        body.put("minRole", minRole);
        body.put("rulesLocked", locked);
        return api.put("/api/v1/services/" + service + "/permissions/api", body);
    }

    static JsonNode ok(Api.Resp r) {
        assertEquals(200, r.status(), r.text());
        return r.json();
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** 建修改单并提交(项目无需审批 = 直接发布)。 */
    @SuppressWarnings("unchecked")
    long published(U who, World w, String service, String key, long base, String field) {
        long id = changeId(createChange(who.api(), w.project, item(service, key, base, rules(field))));
        ok(who.api().post("/api/v1/changes/" + id + "/submit", null));
        return id;
    }

    private static List<String> names(JsonNode array, String field) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.get(field).asText()));
        return out;
    }

    private static List<String> docKeys(JsonNode doc) {
        List<String> out = new ArrayList<>();
        doc.path("data").path("apiList").forEach(c -> c.path("methodList").forEach(m -> out.add(m.get("key").asText())));
        return out;
    }

    // ---- 服务级覆盖 ----

    @Test
    @SuppressWarnings("unchecked")
    void invisibleServiceDisappearsEverywhere() {
        try (World w = new World()) {
            published(w.maintainer, w, w.a, GET, 0, "id");
            long onB = published(w.maintainer, w, w.b, GET, 0, "id");
            long both = changeId(createChange(w.maintainer.api(), w.project, item(w.a, PAY, 0L, rules("x")),
                    item(w.b, PAY, 0L, rules("x"))));
            w.fb.fields = List.of("id");
            refresh(w.b);
            Api d = w.developer.api();
            assertEquals(2, ok(d.get("/api/v1/services")).size());
            assertEquals(1, ok(d.get("/api/v1/releases?service=" + w.b)).get("total").asInt());
            long release = ok(d.get("/api/v1/releases?service=" + w.b)).get("items").get(0).get("id").asLong();

            ok(override(w.admin, w.b, w.developer, "NONE"));

            assertEquals(List.of(w.a), names(ok(d.get("/api/v1/services")), "service"));
            assertEquals(1, ok(d.get("/api/v1/projects/" + w.project)).get("serviceCount").asInt());
            for (String path : List.of("/api/v1/docs/" + w.b, "/api/v1/rules/" + w.b,
                    "/api/v1/rules/" + w.b + "/item?key=" + enc(GET), "/api/v1/rules/" + w.b + "/history",
                    "/api/v1/presence?service=" + w.b, "/api/v1/releases/" + release, "/api/v1/releases/" + release + "/snapshot",
                    "/api/v1/services/" + w.b + "/diff-ignore", "/api/v1/services/" + w.b + "/permissions",
                    "/api/v1/changes/" + onB, "/api/v1/changes/" + both, "/api/v1/changes/" + onB + "/comments")) {
                assertEquals(404, d.get(path).status(), path);
            }
            JsonNode hits = ok(d.get("/api/v1/docs/search?q=" + enc("订单")));
            assertTrue(hits.size() > 0);
            assertFalse(names(hits, "service").contains(w.b), hits.toString());
            assertEquals(0, ok(d.get("/api/v1/releases?service=" + w.b)).get("total").asInt());
            List<String> listed = names(ok(d.get("/api/v1/changes?size=200&projectId=" + w.project)).get("items"), "id");
            assertFalse(listed.contains(String.valueOf(onB)) || listed.contains(String.valueOf(both)), listed.toString());
            String audit = d.get("/api/v1/audit?size=200&projectId=" + w.project).text();
            assertFalse(audit.contains(w.b), audit);
            assertTrue(audit.contains(w.a));
            assertEquals(403, d.get("/api/v1/audit/export?format=csv").status(), "开发不能导出");
            assertEquals(400, createChange(d, w.project, item(w.b, GET, 1L, rules("y"))).status(), "不可见服务不能建单");

            // 只读成员看不到 B 以后,别的成员不受影响
            assertEquals(2, ok(w.viewer.api().get("/api/v1/services")).size());
            // 取消覆盖恢复
            ok(override(w.admin, w.b, w.developer, null));
            assertEquals(2, ok(d.get("/api/v1/services")).size());
            assertEquals(200, d.get("/api/v1/changes/" + both).status());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void overrideLowersAndRaisesRolePerService() {
        try (World w = new World()) {
            ok(override(w.maintainer.api(), w.a, w.developer, "VIEWER"));
            Api d = w.developer.api();
            assertEquals("VIEWER", ok(d.get("/api/v1/services")).get(0).get("myRole").asText());
            assertEquals(200, d.get("/api/v1/docs/" + w.a).status());
            assertEquals(403, createChange(d, w.project, item(w.a, GET, 0L, rules("id"))).status());
            assertEquals(200, createChange(d, w.project, item(w.b, GET, 0L, rules("id"))).status());
            // 一张单里只要有一个服务不够角色就整张拒绝
            assertEquals(403, createChange(d, w.project, item(w.a, GET, 0L, rules("id")), item(w.b, PAY, 0L, rules("id"))).status());
            assertEquals(403, d.put("/api/v1/presence", Map.of("service", w.a, "ruleKey", GET)).status());
            assertEquals(0, ok(d.get("/api/v1/audit?service=" + w.a)).get("total").asInt(), "降为只读后查不到该服务审计");

            // 只读成员在 A 上升为维护者
            ok(override(w.maintainer.api(), w.a, w.viewer, "MAINTAINER"));
            Api v = w.viewer.api();
            long mine = changeId(createChange(v, w.project, item(w.a, GET, 0L, rules("id"))));
            ok(v.post("/api/v1/changes/" + mine + "/submit", null));
            assertEquals(403, createChange(v, w.project, item(w.b, GET, 0L, rules("id"))).status());
            assertTrue(ok(v.get("/api/v1/audit?service=" + w.a)).get("total").asInt() > 0);
            assertEquals(200, v.get("/api/v1/audit/export?format=json&service=" + w.a).status());
            assertFalse(v.get("/api/v1/audit/export?format=json").text().contains("\"service\":\"" + w.b));
            assertEquals(200, mark(v, w.a, PAY, null, true).status(), "覆盖得到的维护者能管接口标记");
            ok(mark(v, w.a, PAY, null, false));
            assertEquals(403, override(v, w.a, w.developer, null).status(), "但不能改成员角色");
            assertFalse(ok(v.get("/api/v1/services/" + w.a + "/permissions")).get("canManageMembers").asBoolean());
            assertEquals(403, mark(v, w.b, PAY, null, true).status());

            // 开发在 B 上升为维护者后能审批别人的单;在 A 上不能
            long project = newProject(w.admin, true);
            member(w.admin, project, w.developer, "DEVELOPER");
            member(w.admin, project, w.viewer, "DEVELOPER");
            String c = newService(w.admin, project);
            long pending = changeId(createChange(w.viewer.api(), project, item(c, GET, 0L, rules("id"))));
            ok(w.viewer.api().post("/api/v1/changes/" + pending + "/submit", null));
            assertEquals(403, d.post("/api/v1/changes/" + pending + "/approve", Map.of()).status());
            ok(override(w.admin, c, w.developer, "MAINTAINER"));
            assertEquals("PUBLISHED", ok(d.post("/api/v1/changes/" + pending + "/approve", Map.of())).get("status").asText());
        }
    }

    @Test
    void restrictedMaintainerCannotLiftTheRestriction() {
        try (World w = new World()) {
            ok(override(w.admin, w.b, w.maintainer, "VIEWER"));
            Api m = w.maintainer.api();
            assertEquals(403, m.get("/api/v1/services/" + w.b + "/permissions").status());
            assertEquals(403, override(m, w.b, w.maintainer, null).status());
            assertEquals(403, mark(m, w.b, GET, "DEVELOPER", false).status());
            assertEquals(403, m.patch("/api/v1/services/" + w.b, Map.of("baseUrl", "http://127.0.0.1:1")).status());
            assertEquals(403, m.delete("/api/v1/services/" + w.b).status());
            assertEquals(403, m.post("/api/v1/services", Map.of("service", w.b, "baseUrl", "http://127.0.0.1:1")).status());
            ok(override(w.admin, w.b, w.maintainer, "NONE"));
            assertEquals(404, m.delete("/api/v1/services/" + w.b).status());
            // 移出项目再加回,覆盖仍在
            assertEquals(200, w.admin.delete("/api/v1/projects/" + w.project + "/members/" + w.maintainer.id()).status());
            member(w.admin, w.project, w.maintainer, "MAINTAINER");
            assertEquals(404, m.get("/api/v1/docs/" + w.b).status());
        }
    }

    @Test
    void permissionInputIsValidatedAndAudited() {
        try (World w = new World()) {
            U outsider = newUser(w.admin, "MEMBER");
            assertEquals(400, override(w.admin, w.a, outsider, "VIEWER").status());
            assertEquals(400, override(w.admin, w.a, w.developer, "OWNER").status());
            assertEquals(400, w.admin.put("/api/v1/services/" + w.a + "/permissions/members/" + w.developer.id(), Map.of()).status());
            assertEquals(400, mark(w.admin, w.a, GET, "VIEWER", false).status());
            assertEquals(400, mark(w.admin, w.a, "", "DEVELOPER", false).status());
            assertEquals(403, override(w.developer.api(), w.a, w.viewer, "NONE").status());
            assertEquals(403, mark(w.developer.api(), w.a, GET, "DEVELOPER", false).status());
            assertEquals(404, override(outsider.api(), w.a, w.viewer, "NONE").status());

            ok(override(w.maintainer.api(), w.a, w.viewer, "NONE"));
            ok(mark(w.maintainer.api(), w.a, SECRET, "MAINTAINER", true));
            JsonNode p = ok(w.maintainer.api().get("/api/v1/services/" + w.a + "/permissions"));
            assertEquals(3, p.get("apis").size());
            assertEquals(3, p.get("members").size());
            assertTrue(p.get("canManageMembers").asBoolean());
            for (JsonNode m : p.get("members")) {
                if (m.get("userId").asLong() == w.viewer.id()) {
                    assertEquals("NONE", m.get("override").asText());
                    assertEquals("NONE", m.get("effectiveRole").asText());
                }
            }
            JsonNode role = auditList(w.admin, "action=permission.service_role&service=" + w.a).get("items").get(0);
            assertEquals("NONE", role.get("afterValue").asText());
            assertEquals(w.viewer.username(), role.get("reason").asText());
            JsonNode api = auditList(w.admin, "action=permission.api&service=" + w.a).get("items").get(0);
            assertEquals(SECRET, api.get("ruleKey").asText());
            assertTrue(api.get("afterValue").asText().contains("MAINTAINER"));
            assertTrue(ok(w.admin.get("/api/v1/audit/verify")).get("ok").asBoolean());
        }
    }

    // ---- 敏感接口 ----

    @Test
    @SuppressWarnings("unchecked")
    void sensitiveApiIsHiddenFromDocsSearchRulesChangesReleasesAuditAndExport() throws Exception {
        try (World w = new World(); LocalHttp hook = new LocalHttp()) {
            ok(w.admin.post("/api/v1/webhooks", Map.of("projectId", w.project, "name", "通知", "url", hook.url() + "/h",
                    "events", List.of("change.published", "docs.breaking"))));
            published(w.maintainer, w, w.a, GET, 0, "id");
            ok(mark(w.maintainer.api(), w.a, SECRET, "MAINTAINER", false));
            long secretChange = published(w.maintainer, w, w.a, SECRET, 0, "secretid");
            Api d = w.developer.api();

            // 文档与搜索
            JsonNode doc = ok(d.get("/api/v1/docs/" + w.a));
            assertEquals(List.of(GET, PAY), docKeys(doc));
            assertFalse(doc.toString().contains("secret"), doc.toString());
            JsonNode full = ok(w.maintainer.api().get("/api/v1/docs/" + w.a));
            assertEquals(List.of(GET, SECRET, PAY), docKeys(full));
            assertEquals("MAINTAINER", full.path("data").path("apiList").get(0).path("methodList").get(1).get("teamMinRole").asText());
            for (String q : List.of("机密", "/secret", "secretamount")) {
                assertEquals(0, ok(d.get("/api/v1/docs/search?q=" + enc(q))).findValuesAsText("service").stream()
                        .filter(w.a::equals).count(), q);
                assertTrue(ok(w.maintainer.api().get("/api/v1/docs/search?q=" + enc(q))).size() > 0, q);
            }

            // 规则
            assertEquals(List.of(GET), names(ok(d.get("/api/v1/rules/" + w.a)).get("items"), "ruleKey"));
            assertEquals(2, ok(w.maintainer.api().get("/api/v1/rules/" + w.a)).get("items").size());
            assertEquals(404, d.get("/api/v1/rules/" + w.a + "/item?key=" + enc(SECRET)).status());
            assertEquals(404, d.get("/api/v1/rules/" + w.a + "/history?key=" + enc(SECRET)).status());
            assertFalse(d.get("/api/v1/rules/" + w.a + "/history").text().contains(SECRET));
            assertEquals(404, d.get("/api/v1/rules/" + w.a + "/diff?key=" + enc(SECRET) + "&from=1").status());
            assertEquals(404, d.put("/api/v1/presence", Map.of("service", w.a, "ruleKey", SECRET)).status());

            // 修改单
            assertEquals(404, d.get("/api/v1/changes/" + secretChange).status());
            assertFalse(names(ok(d.get("/api/v1/changes?size=200&projectId=" + w.project)).get("items"), "id")
                    .contains(String.valueOf(secretChange)));
            assertEquals(403, createChange(d, w.project, item(w.a, SECRET, 1L, rules("secretid"))).status());

            // 发布记录:三个接口各删一个字段,开发只看到两个
            w.fa.fields = List.of("id");
            refresh(w.a);
            JsonNode mine = ok(d.get("/api/v1/releases?service=" + w.a)).get("items").get(0);
            JsonNode theirs = ok(w.maintainer.api().get("/api/v1/releases?service=" + w.a)).get("items").get(0);
            assertEquals(3, theirs.get("summary").get("breaking").asInt());
            assertEquals(2, mine.get("summary").get("breaking").asInt());
            long release = mine.get("id").asLong();
            JsonNode detail = ok(d.get("/api/v1/releases/" + release));
            assertFalse(detail.toString().contains(SECRET), detail.toString());
            assertEquals(2, detail.get("changes").size());
            for (String side : List.of("old", "new")) {
                Api.Resp snap = d.get("/api/v1/releases/" + release + "/snapshot?side=" + side);
                assertEquals(200, snap.status());
                assertFalse(snap.text().contains("secret"), snap.text());
                assertTrue(w.maintainer.api().get("/api/v1/releases/" + release + "/snapshot?side=" + side).text().contains(SECRET));
            }
            assertEquals(403, d.get("/api/v1/services/" + w.a + "/diff-ignore").status());
            assertEquals(200, w.maintainer.api().get("/api/v1/services/" + w.a + "/diff-ignore").status());

            // 只有敏感接口变化的记录,对开发不存在
            w.fa.http.handler = req -> new LocalHttp.Res(200, w.fa.doc().replace("字段secretid", "改过的说明"));
            refresh(w.a);
            assertEquals(2, ok(w.maintainer.api().get("/api/v1/releases?service=" + w.a)).get("total").asInt());
            assertEquals(1, ok(d.get("/api/v1/releases?service=" + w.a)).get("total").asInt());
            long secretRelease = ok(w.maintainer.api().get("/api/v1/releases?service=" + w.a)).get("items").get(0).get("id").asLong();
            assertEquals(404, d.get("/api/v1/releases/" + secretRelease).status());

            // 审计与导出
            assertFalse(d.get("/api/v1/audit?size=200&projectId=" + w.project).text().contains(SECRET));
            assertEquals(0, ok(d.get("/api/v1/audit?ruleKey=" + enc(SECRET))).get("total").asInt());
            JsonNode all = auditList(w.admin, "ruleKey=" + enc(SECRET));
            assertTrue(all.get("total").asInt() > 0);
            assertEquals(404, d.get("/api/v1/audit/" + all.get("items").get(0).get("id").asLong()).status());
            assertEquals(200, w.maintainer.api().get("/api/v1/audit/" + all.get("items").get(0).get("id").asLong()).status());
            // 开发靠覆盖拿到维护者前不能导出;把他在 B 上升为维护者后导出里也没有 A 的敏感内容
            ok(override(w.admin, w.b, w.developer, "MAINTAINER"));
            assertFalse(d.get("/api/v1/audit/export?format=csv").text().contains(SECRET));
            assertTrue(w.maintainer.api().get("/api/v1/audit/export?format=csv").text().contains(SECRET));

            // Webhook:敏感接口打码,不带字段内容
            hook.await(r -> r.body().contains("docs.breaking"), 1, 5000);
            hook.await(r -> r.body().contains("change.published"), 2, 5000);
            for (LocalHttp.Req r : hook.requests) {
                assertFalse(r.body().contains(SECRET) || r.body().contains("secretamount"), r.body());
            }
            assertTrue(hook.requests.stream().anyMatch(r -> r.body().contains("(敏感接口)")));

            // minRole=DEVELOPER:开发可见,只读不可见
            ok(mark(w.maintainer.api(), w.a, SECRET, "DEVELOPER", false));
            assertEquals(3, docKeys(ok(d.get("/api/v1/docs/" + w.a))).size());
            assertEquals(2, docKeys(ok(w.viewer.api().get("/api/v1/docs/" + w.a))).size());
            assertEquals(404, w.viewer.api().get("/api/v1/rules/" + w.a + "/item?key=" + enc(SECRET)).status());
        }
    }

    @Test
    void mcpAuditHidesSensitiveTargetsAndInvisibleServices() {
        try (World w = new World()) {
            jdbc.execute("DROP TABLE IF EXISTS csap_apidoc_mcp_audit");
            jdbc.execute("CREATE TABLE csap_apidoc_mcp_audit (id BIGINT PRIMARY KEY, service VARCHAR(128) NOT NULL, at BIGINT NOT NULL,"
                    + " caller VARCHAR(128), remote_address VARCHAR(64), tool VARCHAR(128), target VARCHAR(512), arguments VARCHAR(2000),"
                    + " status INT, success SMALLINT, result VARCHAR(2000), duration_ms BIGINT)");
            try {
                mcp.resetCache();
                String[][] rows = {{w.a, "GET /api/orders/7"}, {w.a, "GET /api/secret/{id}"}, {w.a, "GET /ctx/api/secret/9?x=1"},
                        {w.a, "POST /api/pay"}, {w.b, "GET /api/secret/1"}};
                for (int i = 0; i < rows.length; i++) {
                    jdbc.update("INSERT INTO csap_apidoc_mcp_audit (id, service, at, tool, target, status, success, duration_ms)"
                            + " VALUES (?, ?, ?, 't', ?, 200, 1, 1)", i + 1, rows[i][0], System.currentTimeMillis(), rows[i][1]);
                }
                ok(mark(w.maintainer.api(), w.a, SECRET, "MAINTAINER", false));
                Api d = w.developer.api();
                JsonNode mine = ok(d.get("/api/v1/audit/mcp?size=100"));
                assertEquals(3, mine.get("total").asInt(), mine.toString());
                assertEquals(5, ok(w.maintainer.api().get("/api/v1/audit/mcp?size=100")).get("total").asInt());
                ok(override(w.admin, w.b, w.developer, "MAINTAINER"));
                JsonNode export = ok(d.get("/api/v1/audit/export?kind=mcp&format=json"));
                assertEquals(1, export.size(), "只有覆盖成维护者的 B 能导出");
                ok(override(w.admin, w.b, w.developer, "NONE"));
                assertEquals(2, ok(d.get("/api/v1/audit/mcp?size=100")).get("total").asInt());
            } finally {
                jdbc.execute("DROP TABLE csap_apidoc_mcp_audit");
                mcp.resetCache();
            }
        }
    }

    // ---- 规则锁定 ----

    @Test
    @SuppressWarnings("unchecked")
    void lockedRulesCanOnlyBeChangedByMaintainers() {
        try (World w = new World()) {
            Api d = w.developer.api();
            published(w.developer, w, w.a, PAY, 0, "payid");
            long draft = changeId(createChange(d, w.project, item(w.a, PAY, 1L, rules("payamount"))));
            ok(mark(w.maintainer.api(), w.a, PAY, null, true));

            assertEquals(403, createChange(d, w.project, item(w.a, PAY, 1L, rules("x"))).status());
            assertEquals(403, d.post("/api/v1/changes/" + draft + "/submit", null).status(), "锁定前建的草稿也不能提交");
            assertEquals(403, d.patch("/api/v1/changes/" + draft, Map.of("title", "改标题")).status());
            long history = ok(d.get("/api/v1/rules/" + w.a + "/history?key=" + enc(PAY))).get(0).get("id").asLong();
            assertEquals(403, d.post("/api/v1/rules/" + w.a + "/rollback",
                    Map.of("key", PAY, "historyId", history, "reason", "r")).status());
            // 能看不能改;列表里标着锁定
            assertEquals(200, d.get("/api/v1/rules/" + w.a + "/item?key=" + enc(PAY)).status());
            assertTrue(ok(d.get("/api/v1/rules/" + w.a)).get("items").get(0).get("rulesLocked").asBoolean());
            assertEquals(200, createChange(d, w.project, item(w.a, GET, 0L, rules("id"))).status(), "其它规则不受影响");

            published(w.maintainer, w, w.a, PAY, 1, "payamount");
            assertEquals(200, w.admin.post("/api/v1/rules/" + w.a + "/rollback",
                    Map.of("key", PAY, "historyId", history, "reason", "r")).status());
            ok(mark(w.maintainer.api(), w.a, PAY, null, false));
            assertEquals(200, createChange(d, w.project, item(w.a, PAY, 2L, rules("x"))).status());
        }
    }
}
