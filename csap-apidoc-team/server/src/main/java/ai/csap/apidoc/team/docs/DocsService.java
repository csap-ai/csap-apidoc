package ai.csap.apidoc.team.docs;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import ai.csap.apidoc.team.common.Json;
import ai.csap.apidoc.team.config.TeamProperties;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.env.Env;
import ai.csap.apidoc.team.env.Environments;
import ai.csap.apidoc.team.perm.ApiAcl;
import ai.csap.apidoc.team.perm.DocFilter;
import ai.csap.apidoc.team.perm.Permissions;
import ai.csap.apidoc.team.release.ApiDoc;
import ai.csap.apidoc.team.release.ReleaseService;
import ai.csap.apidoc.team.service.ServiceService;
import ai.csap.apidoc.team.webhook.WebhookEvent;
import ai.csap.apidoc.team.webhook.WebhookService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;

/**
 * 文档中心:定时从在线服务拉取 {baseUrl}{docPath},缓存在内存;失败保留上次结果并标记 stale;内存搜索索引。
 * 服务状态与离线事件也在这里计算。内容有变化时交给 {@link ReleaseService} 记快照与发布记录。
 */
@Service
public class DocsService {

    private static final Logger log = LoggerFactory.getLogger(DocsService.class);
    private static final long OFFLINE_EVENT_GAP_MS = 10 * 60 * 1000L;
    private static final long MAX_BYTES = 64L * 1024 * 1024;

    public record Cached(String json, long fetchedAt, boolean stale, List<Entry> index) {
    }

    public record Entry(String env, String service, String method, String path, String title, String description, List<String[]> fields,
                        String key) {
    }

    private final ServiceService services;
    private final TeamProperties props;
    private final Db db;
    private final WebhookService webhooks;
    private final Environments environments;
    private final ReleaseService releases;
    private final Permissions permissions;
    private final HttpClient http;
    private final ExecutorService pool = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "csap-team-docs");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    /** 最近一次拉取是否失败 */
    private final Map<String, Boolean> failed = new ConcurrentHashMap<>();
    private final Map<String, String> lastStatus = new ConcurrentHashMap<>();
    private final Map<String, Long> lastOfflineEvent = new ConcurrentHashMap<>();
    /** 同一 (环境, 服务) 的拉取与记快照串行,避免重复记录和新旧顺序颠倒 */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public DocsService(ServiceService services, TeamProperties props, Db db, WebhookService webhooks, Environments environments,
                       ReleaseService releases, Permissions permissions) {
        this.permissions = permissions;
        this.services = services;
        this.props = props;
        this.db = db;
        this.webhooks = webhooks;
        this.environments = environments;
        this.releases = releases;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(props.getDocs().getTimeoutSeconds())).build();
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    private static String k(String env, String service) {
        return env + "\u0000" + service;
    }

    public Cached cached(String env, String service) {
        return cache.get(k(env, service));
    }

    @Scheduled(initialDelayString = "5", fixedDelayString = "${csap.team.docs.refresh-seconds:60}", timeUnit = TimeUnit.SECONDS)
    public void refreshAll() {
        try {
            List<ServiceService.EnvRow> rows = services.allEnvRows().stream().filter(r -> environments.find(r.env()) != null).toList();
            List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
            for (ServiceService.EnvRow r : rows) {
                fs.add(pool.submit(() -> refresh(r)));
            }
            for (java.util.concurrent.Future<?> f : fs) {
                try {
                    f.get(60, TimeUnit.SECONDS);
                } catch (Exception e) {
                    // 单个服务拉取异常不影响其他服务
                }
            }
            long now = System.currentTimeMillis();
            for (ServiceService.EnvRow r : rows) {
                checkOffline(r, now);
            }
        } catch (RuntimeException e) {
            log.warn("刷新文档缓存失败: {}", e.getMessage());
        }
    }

    /** 后台拉取一次(手工添加服务后马上看),不阻塞请求。 */
    public void refreshAsync(ServiceService.EnvRow r) {
        pool.submit(() -> refresh(r));
    }

    /** 立刻拉取一个服务。 */
    public boolean refresh(ServiceService.EnvRow r) {
        synchronized (locks.computeIfAbsent(k(r.env(), r.service()), x -> new Object())) {
            return fetchAndCache(r);
        }
    }

    private boolean fetchAndCache(ServiceService.EnvRow r) {
        long now = System.currentTimeMillis();
        String base = "REGISTERED".equals(r.source()) ? services.onlineInstanceUrl(r.env(), r.service(), now) : r.baseUrl();
        if (base == null) {
            return false;
        }
        try {
            String body = fetch(base + r.docPath());
            JsonNode root = Json.read(body);
            cache.put(k(r.env(), r.service()), new Cached(body, System.currentTimeMillis(), false,
                    buildIndex(r.env(), r.service(), root)));
            learn(r.service(), root);
            failed.put(k(r.env(), r.service()), false);
            if ("MANUAL".equals(r.source())) {
                db.update("UPDATE csap_team_service_env SET last_seen_at = ? WHERE service = ? AND env_key = ?", System.currentTimeMillis(),
                        r.service(), r.env());
            }
            snapshot(r, base, body);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            failed.put(k(r.env(), r.service()), true);
            Cached old = cache.get(k(r.env(), r.service()));
            if (old != null && !old.stale()) {
                cache.put(k(r.env(), r.service()), new Cached(old.json(), old.fetchedAt(), true, old.index()));
            }
            log.warn("拉取服务 {}({})的文档失败: {}", r.service(), r.env(), e.getMessage());
            return false;
        }
    }

    /** 设置过敏感 / 锁定的接口,记下文档里的方法和路径(MCP 审计过滤用)。 */
    private void learn(String service, JsonNode root) {
        try {
            List<ApiAcl> acls = permissions.acls(service);
            if (acls.isEmpty()) {
                return;
            }
            Map<String, DocFilter.Method> methods = DocFilter.methods(root);
            for (ApiAcl a : acls) {
                DocFilter.Method m = methods.get(a.apiKey());
                if (m != null) {
                    permissions.learn(a, m.methods(), m.paths());
                }
            }
        } catch (RuntimeException e) {
            log.warn("更新服务 {} 的接口权限记录失败: {}", service, e.getMessage());
        }
    }

    /** 拉一次文档;不是 2xx 或不是 JSON 时抛异常。 */
    private String fetch(String url) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(props.getDocs().getTimeoutSeconds())).header("Accept", "application/json").GET();
        for (Map.Entry<String, String> h : props.getDocs().getHeaders().entrySet()) {
            b.header(h.getKey(), h.getValue());
        }
        HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() / 100 != 2) {
            throw new IllegalStateException("HTTP " + res.statusCode());
        }
        String body = res.body();
        if (body == null || body.length() > MAX_BYTES || Json.read(body) == null) {
            throw new IllegalStateException("返回内容不是有效的 JSON 文档");
        }
        return body;
    }

    /** 内容有变化就记快照;失败只记日志,不影响文档中心。 */
    private void snapshot(ServiceService.EnvRow r, String base, String body) {
        try {
            ApiDoc doc;
            try {
                doc = ApiDoc.parse(body);
            } catch (IllegalArgumentException e) {
                log.debug("服务 {}({})的文档无法用于对比: {}", r.service(), r.env(), e.getMessage());
                return;
            }
            String hash = doc.contentHash();
            if (!releases.changed(r.env(), r.service(), hash)) {
                return;
            }
            if ("REGISTERED".equals(r.source()) && !instancesAgree(r, base, hash)) {
                log.info("服务 {}({})的各实例文档不一致(可能正在滚动发布),暂不记录", r.service(), r.env());
                return;
            }
            releases.record(r.env(), r.service(), doc);
        } catch (RuntimeException e) {
            log.warn("记录服务 {}({})的文档快照失败: {}", r.service(), r.env(), e.getMessage());
        }
    }

    /** 其它在线实例的文档是否也是这份;拉不到的实例忽略。 */
    private boolean instancesAgree(ServiceService.EnvRow r, String base, String hash) {
        for (String other : services.onlineInstanceUrls(r.env(), r.service(), System.currentTimeMillis())) {
            if (other.equals(base)) {
                continue;
            }
            try {
                if (!ApiDoc.parse(fetch(other + r.docPath())).contentHash().equals(hash)) {
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception e) {
                log.debug("服务 {}({})的一个实例拉取失败: {}", r.service(), r.env(), e.getMessage());
            }
        }
        return true;
    }

    /** ONLINE / STALE / OFFLINE。 */
    public String status(ServiceService.EnvRow r, long now) {
        Cached c = cache.get(k(r.env(), r.service()));
        boolean failedLast = Boolean.TRUE.equals(failed.get(k(r.env(), r.service())));
        if ("REGISTERED".equals(r.source())) {
            if (services.onlineInstances(r.env(), r.service(), now) == 0) {
                return "OFFLINE";
            }
            return failedLast && c != null ? "STALE" : "ONLINE";
        }
        if (c == null) {
            return "OFFLINE";
        }
        return failedLast ? "STALE" : "ONLINE";
    }

    private void checkOffline(ServiceService.EnvRow r, long now) {
        String key = k(r.env(), r.service());
        String s = status(r, now);
        String prev = lastStatus.put(key, s);
        if ("OFFLINE".equals(s) && prev != null && !"OFFLINE".equals(prev)) {
            Long last = lastOfflineEvent.get(key);
            if (last == null || now - last >= OFFLINE_EVENT_GAP_MS) {
                lastOfflineEvent.put(key, now);
                ServiceService.Row svc = services.get(r.service());
                Long projectId = svc == null ? null : svc.projectId();
                String pname = projectId == null ? null
                        : db.one("SELECT name FROM csap_team_project WHERE id = ?", (rs, i) -> rs.getString(1), projectId);
                Env env = environments.find(r.env());
                String envName = env == null ? r.env() : env.name();
                webhooks.fire(new WebhookEvent("service.offline", now, projectId, pname, null, null, null,
                        List.of(WebhookEvent.item(r.service(), null)),
                        "服务 " + r.service() + (environments.multiple() ? "(" + envName + ")" : "") + " 已离线", r.env(), envName));
            }
        }
    }

    public void forget(String env, String service) {
        String key = k(env, service);
        cache.remove(key);
        failed.remove(key);
        lastStatus.remove(key);
        lastOfflineEvent.remove(key);
    }

    /** 整个服务被删除:所有环境的缓存一起清掉。 */
    public void forgetAll(String service) {
        String suffix = "\u0000" + service;
        for (String key : new ArrayList<>(cache.keySet())) {
            if (key.endsWith(suffix)) {
                String env = key.substring(0, key.length() - suffix.length());
                forget(env, service);
            }
        }
    }

    // ---- 搜索 ----

    static List<Entry> buildIndex(String service, JsonNode root) {
        return buildIndex(null, service, root);
    }

    static List<Entry> buildIndex(String env, String service, JsonNode root) {
        List<Entry> out = new ArrayList<>();
        JsonNode data = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
        for (String listName : new String[] {"apiList", "globalApiList"}) {
            JsonNode controllers = data.get(listName);
            if (controllers == null || !controllers.isArray()) {
                continue;
            }
            for (JsonNode c : controllers) {
                JsonNode methods = c.get("methodList");
                if (methods == null || !methods.isArray()) {
                    continue;
                }
                List<String> controllerPaths = strings(c.get("path"));
                for (JsonNode m : methods) {
                    addMethod(out, env, service, controllerPaths, m);
                }
            }
        }
        return out;
    }

    private static void addMethod(List<Entry> out, String env, String service, List<String> controllerPaths, JsonNode m) {
        // 标题优先取方法的 value(中文说明),为空再取 name / simpleName
        String title = firstText(m, "value", "name", "simpleName");
        String desc = text(m, "description");
        List<String[]> fields = new ArrayList<>();
        collectModels(m.get("request"), fields, 0);
        collectModels(m.get("response"), fields, 0);
        List<String> methodPaths = strings(m.get("paths"));
        List<String> verbs = strings(m.get("methods"));
        if (verbs.isEmpty()) {
            verbs = List.of("ANY");
        }
        // 完整路径 = 控制器 path[i] + 方法 paths[j];任一为空时只取另一个
        List<String> paths = new ArrayList<>();
        for (String cp : controllerPaths.isEmpty() ? List.of("") : controllerPaths) {
            for (String mp : methodPaths.isEmpty() ? List.of("") : methodPaths) {
                paths.add(join(cp, mp));
            }
        }
        for (String p : paths) {
            for (String v : verbs) {
                out.add(new Entry(env, service, v, p, title, desc, fields, text(m, "key")));
            }
        }
    }

    static String join(String a, String b) {
        if (a.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return a;
        }
        return a.replaceAll("/+$", "") + (b.startsWith("/") ? b : "/" + b);
    }

    private static void collectModels(JsonNode models, List<String[]> out, int depth) {
        if (models == null || !models.isArray() || depth > 6) {
            return;
        }
        for (JsonNode model : models) {
            collectParams(model.get("parameters"), out, depth);
        }
    }

    private static void collectParams(JsonNode params, List<String[]> out, int depth) {
        if (params == null || !params.isArray() || depth > 8) {
            return;
        }
        for (JsonNode p : params) {
            String name = firstText(p, "name", "keyName", "key");
            if (name != null && !name.isEmpty()) {
                out.add(new String[] {name, text(p, "description")});
            }
            collectParams(p.get("parameters"), out, depth + 1);
            JsonNode children = p.get("children");
            if (children != null && children.isObject()) {
                collectParams(children.get("parameters"), out, depth + 1);
            }
        }
    }

    private static List<String> strings(JsonNode n) {
        List<String> l = new ArrayList<>();
        if (n != null && n.isArray()) {
            n.forEach(x -> l.add(x.asText()));
        } else if (n != null && n.isTextual()) {
            l.add(n.asText());
        }
        return l;
    }

    private static String text(JsonNode n, String k) {
        JsonNode v = n.get(k);
        return v == null || v.isNull() ? "" : v.asText("");
    }

    private static String firstText(JsonNode n, String... ks) {
        for (String k : ks) {
            String t = text(n, k);
            if (!t.isEmpty()) {
                return t;
            }
        }
        return "";
    }

    public record Hit(String env, String service, String method, String path, String title, String matchedIn, String snippet) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("env", env);
            m.put("service", service);
            m.put("method", method);
            m.put("path", path);
            m.put("title", title);
            m.put("matchedIn", matchedIn);
            m.put("snippet", snippet);
            return m;
        }
    }

    /** 包含匹配(不区分大小写,中文直接子串),最多 100 条;services 为 null 表示全部。 */
    public List<Hit> search(String env, String q, Set<String> only, Predicate<Entry> visible) {
        List<Hit> hits = new ArrayList<>();
        if (q == null || q.isBlank()) {
            return hits;
        }
        String needle = q.trim().toLowerCase(Locale.ROOT);
        List<String> names = new ArrayList<>();
        String prefix = env + "\u0000";
        for (String key : cache.keySet()) {
            if (key.startsWith(prefix)) {
                names.add(key.substring(prefix.length()));
            }
        }
        java.util.Collections.sort(names);
        for (String svc : names) {
            if (only != null && !only.contains(svc)) {
                continue;
            }
            Cached cached = cache.get(prefix + svc);
            if (cached == null) {
                continue;
            }
            for (Entry e : cached.index()) {
                Hit h = match(e, needle);
                if (h != null && visible.test(e)) {
                    hits.add(h);
                    if (hits.size() >= 100) {
                        return hits;
                    }
                }
            }
        }
        return hits;
    }

    private static Hit match(Entry e, String needle) {
        if (e.path().toLowerCase(Locale.ROOT).contains(needle) || e.method().toLowerCase(Locale.ROOT).contains(needle)) {
            return new Hit(e.env(), e.service(), e.method(), e.path(), e.title(), "path", e.method() + " " + e.path());
        }
        if (e.title().toLowerCase(Locale.ROOT).contains(needle)) {
            return new Hit(e.env(), e.service(), e.method(), e.path(), e.title(), "title", e.title());
        }
        if (e.description().toLowerCase(Locale.ROOT).contains(needle)) {
            return new Hit(e.env(), e.service(), e.method(), e.path(), e.title(), "description", around(e.description(), needle));
        }
        for (String[] f : e.fields()) {
            if (f[0].toLowerCase(Locale.ROOT).contains(needle) || f[1].toLowerCase(Locale.ROOT).contains(needle)) {
                return new Hit(e.env(), e.service(), e.method(), e.path(), e.title(), "field", f[1].isEmpty() ? f[0] : f[0] + ": " + f[1]);
            }
        }
        return null;
    }

    private static String around(String text, String needleLower) {
        int i = text.toLowerCase(Locale.ROOT).indexOf(needleLower);
        int from = Math.max(0, i - 30);
        int to = Math.min(text.length(), i + needleLower.length() + 60);
        return (from > 0 ? "…" : "") + text.substring(from, to) + (to < text.length() ? "…" : "");
    }
}
