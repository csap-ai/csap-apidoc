package ai.csap.apidoc.team.release;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import ai.csap.apidoc.team.common.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 从 /csap/apidoc 抽出来、用于比较的精简文档。是 Go {@code csap-apidoc-go/apidiff/doc_model.go} 的移植,
 * 两边结果必须一致(黄金用例 {@code csap-apidoc-go/apidiff/testdata/golden})。改这里之前先改 Go。
 */
public record ApiDoc(String title, String version, Map<String, Endpoint> endpoints, Map<String, List<String>> enums) {

    public static final String SNAPSHOT_FORMAT = "csap-apidoc-snapshot/1";
    private static final int MAX_DEPTH = 16;

    /** Go 按字节(即码点)排序;String.compareTo 按 UTF-16 单元,增补字符上结果不同。 */
    static final Comparator<String> ORDER = (a, b) -> {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i);
            int y = b.codePointAt(j);
            if (x != y) {
                return Integer.compare(x, y);
            }
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    };

    public record Endpoint(String id, String description, String status, List<String> methods, List<String> paths, String paramType,
                           Map<String, Boolean> headers, Map<String, Field> request, Map<String, Field> response) {
    }

    public record Field(String dataType, String modelType, String paramType, boolean required, long length, String description,
                        List<String> validate) {
    }

    /** 解析 /csap/apidoc 的完整返回(带外层 data)、只有 data 的内容,或快照文件;不是这几种时抛 IllegalArgumentException。 */
    public static ApiDoc parse(String json) {
        JsonNode root = Json.read(json);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("不是有效的 JSON 对象");
        }
        String format = text(root, "format");
        if (!format.isEmpty()) {
            if (!SNAPSHOT_FORMAT.equals(format)) {
                throw new IllegalArgumentException("不支持的快照格式 " + format);
            }
            return fromSnapshot(root);
        }
        JsonNode data = root.hasNonNull("data") ? root.get("data") : root;
        JsonNode apiList = data.get("apiList");
        if (apiList == null || !apiList.isArray()) {
            throw new IllegalArgumentException("没有 apiList,不像是 /csap/apidoc 的返回");
        }
        return reduce(data);
    }

    // ---- /csap/apidoc -> 精简文档 ----

    private static ApiDoc reduce(JsonNode data) {
        Map<String, Endpoint> endpoints = new TreeMap<>(ORDER);
        for (JsonNode c : data.path("apiList")) {
            Set<String> hiddenNames = new java.util.HashSet<>(strings(c.get("hiddenMethod")));
            for (JsonNode m : c.path("methodList")) {
                // 隐藏的接口按"不存在"处理:新隐藏等同于下线
                if (bool(c, "hidden") || bool(m, "hidden") || hiddenNames.contains(text(m, "name"))) {
                    continue;
                }
                List<String> methods = upper(strings(m.get("methods")));
                List<String> paths = fullPaths(strings(m.get("apiPath")), strings(m.get("paths")));
                Map<String, Boolean> headers = new TreeMap<>(ORDER);
                for (JsonNode h : m.path("methodHeaders")) {
                    if (bool(h, "hidden") || text(h, "key").isEmpty()) {
                        continue;
                    }
                    headers.put(text(h, "key"), bool(h, "required"));
                }
                Map<String, Field> request = new TreeMap<>(ORDER);
                Map<String, Field> response = new TreeMap<>(ORDER);
                for (JsonNode md : m.path("request")) {
                    flatten(md, text(md, "methodParamName"), request);
                }
                for (JsonNode md : m.path("response")) {
                    flatten(md, "", response);
                }
                String id = text(m, "key");
                if (id.isEmpty()) {
                    id = String.join(",", methods) + " " + String.join(",", paths);
                }
                id = uniqueId(endpoints, id);
                endpoints.put(id, new Endpoint(id, firstNonEmpty(text(m, "description"), text(m, "value")), text(m, "status"), methods,
                        paths, text(m, "paramType"), headers, request, response));
            }
        }
        Map<String, List<String>> enums = new TreeMap<>(ORDER);
        for (JsonNode en : data.path("docEnumList")) {
            String name = firstNonEmpty(text(en, "name"), text(en, "value"));
            List<String> values = enums.computeIfAbsent(name, k -> new ArrayList<>());
            for (JsonNode c : en.path("enumList")) {
                values.add(firstNonEmpty(text(c, "code"), text(c, "name")));
            }
        }
        data.path("enumList").fields().forEachRemaining(e -> {
            for (JsonNode item : e.getValue()) {
                for (String k : new String[] {"code", "name", "value"}) {
                    if (!item.has(k)) {
                        continue;
                    }
                    String v = goString(item.get(k));
                    if (!v.isEmpty()) {
                        enums.computeIfAbsent(e.getKey(), x -> new ArrayList<>()).add(v);
                        break;
                    }
                }
            }
        });
        enums.replaceAll((k, v) -> dedupSorted(v));
        ApiDoc doc = new ApiDoc(text(data.path("apiInfo"), "title"), text(data.path("apiInfo"), "version"), endpoints, enums);
        return doc;
    }

    private static void flatten(JsonNode model, String prefix, Map<String, Field> out) {
        for (JsonNode p : model.path("parameters")) {
            flattenParam(p, prefix, out, 0);
        }
    }

    private static void flattenParam(JsonNode p, String prefix, Map<String, Field> out, int depth) {
        String name = text(p, "name");
        if (!p.isObject() || bool(p, "hidden") || name.isEmpty() || depth > MAX_DEPTH) {
            return;
        }
        String path = prefix.isEmpty() ? name : prefix + "." + name;
        List<String> validate = new ArrayList<>();
        for (JsonNode v : p.path("validate")) {
            validate.add(text(v, "type") + "|" + text(v, "pattern") + "|" + text(v, "code") + "|" + v.path("level").asLong(0));
        }
        validate.sort(ORDER);
        out.put(path, new Field(text(p, "dataType"), text(p, "modelType"), text(p, "paramType"), bool(p, "required"),
                p.path("length").asLong(0), firstNonEmpty(text(p, "description"), text(p, "value")), validate));
        for (JsonNode c : p.path("parameters")) {
            flattenParam(c, path, out, depth + 1);
        }
        for (JsonNode c : p.path("children").path("parameters")) {
            flattenParam(c, path, out, depth + 1);
        }
    }

    private static String uniqueId(Map<String, Endpoint> m, String id) {
        if (!m.containsKey(id)) {
            return id;
        }
        for (int i = 2; ; i++) {
            String c = id + "#" + i;
            if (!m.containsKey(c)) {
                return c;
            }
        }
    }

    private static List<String> fullPaths(List<String> base, List<String> sub) {
        List<String> out = new ArrayList<>();
        for (String b : base.isEmpty() ? List.of("") : base) {
            for (String s : sub.isEmpty() ? List.of("") : sub) {
                String p = "/" + trimSlashes(trimSlashes(b) + "/" + trimSlashes(s));
                out.add(p.replace("//", "/"));
            }
        }
        return dedupSorted(out);
    }

    private static String trimSlashes(String s) {
        int from = 0;
        int to = s.length();
        while (from < to && s.charAt(from) == '/') {
            from++;
        }
        while (to > from && s.charAt(to - 1) == '/') {
            to--;
        }
        return s.substring(from, to);
    }

    private static List<String> upper(List<String> in) {
        return dedupSorted(in.stream().map(s -> s.toUpperCase(Locale.ROOT)).toList());
    }

    private static List<String> dedupSorted(List<String> in) {
        TreeSet<String> set = new TreeSet<>(ORDER);
        set.addAll(in);
        return new ArrayList<>(set);
    }

    /** 与 Go 的 fmt.Sprint(any) 一致(枚举取值可能是数字、布尔)。 */
    private static String goString(JsonNode v) {
        if (v.isNull()) {
            return "<nil>";
        }
        if (v.isNumber()) {
            return goFloat(v.doubleValue());
        }
        return v.isValueNode() ? v.asText() : v.toString();
    }

    /** Go 把 JSON 数字读成 float64,%v 按最短表示输出,指数小于 -4 或不小于 6 时用科学计数法。 */
    static String goFloat(double d) {
        if (d == 0) {
            return 1 / d < 0 ? "-0" : "0";
        }
        // Double.toString 给出最短可还原的有效数字
        java.math.BigDecimal bd = new java.math.BigDecimal(Double.toString(d)).stripTrailingZeros();
        String digits = bd.unscaledValue().abs().toString();
        int exp = digits.length() - 1 - bd.scale();
        if (exp < -4 || exp >= 6) {
            String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
            return (d < 0 ? "-" : "") + mantissa + "e" + (exp < 0 ? "-" : "+") + String.format(Locale.ROOT, "%02d", Math.abs(exp));
        }
        return bd.toPlainString();
    }

    // ---- 快照 ----

    private static ApiDoc fromSnapshot(JsonNode root) {
        Map<String, Endpoint> endpoints = new TreeMap<>(ORDER);
        root.path("endpoints").fields().forEachRemaining(e -> {
            JsonNode n = e.getValue();
            Map<String, Boolean> headers = new TreeMap<>(ORDER);
            n.path("headers").fields().forEachRemaining(h -> headers.put(h.getKey(), h.getValue().asBoolean()));
            endpoints.put(e.getKey(), new Endpoint(text(n, "id"), text(n, "description"), text(n, "status"), strings(n.get("methods")),
                    strings(n.get("paths")), text(n, "paramType"), headers, fields(n.path("request")), fields(n.path("response"))));
        });
        Map<String, List<String>> enums = new TreeMap<>(ORDER);
        root.path("enums").fields().forEachRemaining(e -> enums.put(e.getKey(), strings(e.getValue())));
        return new ApiDoc(text(root, "title"), text(root, "version"), endpoints, enums);
    }

    private static Map<String, Field> fields(JsonNode n) {
        Map<String, Field> out = new TreeMap<>(ORDER);
        n.fields().forEachRemaining(e -> {
            JsonNode f = e.getValue();
            out.put(e.getKey(), new Field(text(f, "dataType"), text(f, "modelType"), text(f, "paramType"), bool(f, "required"),
                    f.path("length").asLong(0), text(f, "description"), strings(f.get("validate"))));
        });
        return out;
    }

    /** 快照文件内容({@value #SNAPSHOT_FORMAT}),csap-apidoc-diff 可直接读取。 */
    public String toSnapshot(long createdAtMillis) {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("format", SNAPSHOT_FORMAT);
        if (createdAtMillis > 0) {
            n.put("createdAt", java.time.Instant.ofEpochMilli(createdAtMillis).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
        }
        put(n, "title", title);
        put(n, "version", version);
        content(n);
        return Json.write(n);
    }

    /** 参与去重的内容:只含接口和枚举(不含标题、版本号、时间)。键有序,结果稳定。 */
    public String contentHash() {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        content(n);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Json.write(n).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void content(ObjectNode n) {
        ObjectNode eps = n.putObject("endpoints");
        endpoints.forEach((id, e) -> {
            ObjectNode o = eps.putObject(id);
            o.put("id", e.id());
            put(o, "description", e.description());
            put(o, "status", e.status());
            e.methods().forEach(o.putArray("methods")::add);
            e.paths().forEach(o.putArray("paths")::add);
            put(o, "paramType", e.paramType());
            if (!e.headers().isEmpty()) {
                ObjectNode h = o.putObject("headers");
                e.headers().forEach(h::put);
            }
            putFields(o, "request", e.request());
            putFields(o, "response", e.response());
        });
        if (!enums.isEmpty()) {
            ObjectNode en = n.putObject("enums");
            enums.forEach((k, v) -> v.forEach(en.putArray(k)::add));
        }
    }

    private static void putFields(ObjectNode o, String key, Map<String, Field> fields) {
        if (fields.isEmpty()) {
            return;
        }
        ObjectNode out = o.putObject(key);
        fields.forEach((path, f) -> {
            ObjectNode x = out.putObject(path);
            put(x, "dataType", f.dataType());
            put(x, "modelType", f.modelType());
            put(x, "paramType", f.paramType());
            if (f.required()) {
                x.put("required", true);
            }
            if (f.length() != 0) {
                x.put("length", f.length());
            }
            put(x, "description", f.description());
            if (!f.validate().isEmpty()) {
                f.validate().forEach(x.putArray("validate")::add);
            }
        });
    }

    private static void put(ObjectNode o, String key, String value) {
        if (!value.isEmpty()) {
            o.put(key, value);
        }
    }

    // ---- JSON 读取 ----

    private static String text(JsonNode n, String k) {
        JsonNode v = n.get(k);
        return v == null || v.isNull() ? "" : v.asText("");
    }

    private static boolean bool(JsonNode n, String k) {
        return n.path(k).asBoolean(false);
    }

    private static List<String> strings(JsonNode n) {
        if (n == null || !n.isArray()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        n.forEach(x -> out.add(x.isNull() ? "" : x.asText()));
        return out;
    }

    private static String firstNonEmpty(String a, String b) {
        return a.isEmpty() ? b : a;
    }
}
