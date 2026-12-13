package ai.csap.apidoc.team.perm;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import ai.csap.apidoc.team.common.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** /csap/apidoc 文档与快照里的接口:枚举、按权限裁剪。 */
public final class DocFilter {

    private static final String[] LISTS = {"apiList", "globalApiList"};

    private DocFilter() {
    }

    /** 文档里的一个接口。 */
    public record Method(String key, String title, Set<String> methods, Set<String> paths) {
    }

    /** 路径归一:只有一个前导 /,没有多余的 /。 */
    public static String normalize(String path) {
        String p = ("/" + path).replaceAll("/{2,}", "/");
        return p.length() > 1 && p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }

    private static List<String> strings(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n != null && n.isArray()) {
            n.forEach(x -> out.add(x.asText()));
        } else if (n != null && n.isTextual()) {
            out.add(n.asText());
        }
        return out;
    }

    private static Method method(JsonNode controller, JsonNode m) {
        Set<String> verbs = new LinkedHashSet<>();
        strings(m.get("methods")).forEach(v -> verbs.add(v.toUpperCase(Locale.ROOT)));
        if (verbs.isEmpty()) {
            verbs.add("ANY");
        }
        // 控制器前缀可能写在控制器的 path,也可能写在方法的 apiPath,两种拼法都记
        Set<String> prefixes = new LinkedHashSet<>(strings(m.get("apiPath")));
        prefixes.addAll(strings(controller.get("path")));
        if (prefixes.isEmpty()) {
            prefixes.add("");
        }
        List<String> subs = strings(m.get("paths"));
        Set<String> paths = new LinkedHashSet<>();
        for (String a : prefixes) {
            for (String b : subs.isEmpty() ? List.of("") : subs) {
                paths.add(normalize(a + "/" + b));
            }
        }
        String title = m.path("value").asText("");
        return new Method(m.path("key").asText(""), title.isEmpty() ? m.path("name").asText("") : title, verbs, paths);
    }

    private static JsonNode data(JsonNode root) {
        return root.has("data") && root.get("data").isObject() ? root.get("data") : root;
    }

    /** key -> 接口。 */
    public static Map<String, Method> methods(JsonNode root) {
        Map<String, Method> out = new LinkedHashMap<>();
        for (String list : LISTS) {
            for (JsonNode c : data(root).path(list)) {
                for (JsonNode m : c.path("methodList")) {
                    Method x = method(c, m);
                    if (!x.key().isEmpty()) {
                        out.putIfAbsent(x.key(), x);
                    }
                }
            }
        }
        return out;
    }

    /** 方法+路径是否就是这条设置记录的接口(类改名后 key 变了,靠它兜底)。 */
    public static boolean sameEndpoint(ApiAcl a, Set<String> methods, Set<String> paths) {
        return a.methods().stream().anyMatch(methods::contains) && a.paths().stream().anyMatch(paths::contains);
    }

    /**
     * 按权限裁剪文档:去掉看不到的接口和清空的控制器,给敏感 / 锁定的接口加 teamMinRole、teamRulesLocked。
     * 没有任何设置时原样返回。
     */
    public static String doc(String json, Scope scope, String service, List<ApiAcl> acls) {
        if (acls.isEmpty()) {
            return json;
        }
        JsonNode root = Json.read(json);
        if (root == null) {
            return json;
        }
        List<ApiAcl> hidden = scope.hiddenApis(service);
        for (String list : LISTS) {
            if (!(data(root).get(list) instanceof ArrayNode controllers)) {
                continue;
            }
            for (Iterator<JsonNode> cs = controllers.elements(); cs.hasNext(); ) {
                JsonNode c = cs.next();
                if (!(c.get("methodList") instanceof ArrayNode methods) || methods.isEmpty()) {
                    continue;
                }
                for (Iterator<JsonNode> ms = methods.elements(); ms.hasNext(); ) {
                    JsonNode node = ms.next();
                    Method m = method(c, node);
                    if (hidden.stream().anyMatch(a -> a.apiKey().equals(m.key()) || sameEndpoint(a, m.methods(), m.paths()))) {
                        ms.remove();
                        continue;
                    }
                    ApiAcl a = scope.acl(service, m.key());
                    if (a != null && node instanceof ObjectNode o) {
                        if (a.minRole() != null) {
                            o.put("teamMinRole", a.minRole().name());
                        }
                        o.put("teamRulesLocked", a.rulesLocked());
                    }
                }
                if (methods.isEmpty()) {
                    cs.remove();
                }
            }
        }
        return Json.write(root);
    }

    /** 快照文件({@code endpoints} 按接口标识)去掉看不到的接口。 */
    public static String snapshot(String json, Predicate<String> hiddenEndpoint) {
        JsonNode root = Json.read(json);
        if (root == null || !(root.get("endpoints") instanceof ObjectNode eps)) {
            return json;
        }
        List<String> drop = new ArrayList<>();
        eps.fields().forEachRemaining(e -> {
            if (hiddenEndpoint.test(e.getKey())) {
                drop.add(e.getKey());
            }
        });
        eps.remove(drop);
        return Json.write(root);
    }
}
