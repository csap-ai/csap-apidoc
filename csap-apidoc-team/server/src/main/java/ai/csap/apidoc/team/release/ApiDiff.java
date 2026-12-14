package ai.csap.apidoc.team.release;

import static ai.csap.apidoc.team.release.ApiDoc.ORDER;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 两份精简文档的差异。是 Go {@code csap-apidoc-go/apidiff/diff.go} 的移植:级别、类型、提示文字、排序都必须一致
 * (黄金用例 {@code csap-apidoc-go/apidiff/testdata/golden})。改这里之前先改 Go。
 */
public final class ApiDiff {

    public static final String BREAKING = "breaking";
    public static final String WARNING = "warning";
    public static final String INFO = "info";

    /** 一条差异;字段与 csap-apidoc-diff 的 JSON 输出一致,空值省略。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Change(String level, String kind, String endpoint, String where, String field, String message, String old,
                         @com.fasterxml.jackson.annotation.JsonProperty("new") String newValue,
                         @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean ignored) {

        Change withIgnored() {
            return new Change(level, kind, endpoint, where, field, message, old, newValue, true);
        }

        Change withoutIgnored() {
            return new Change(level, kind, endpoint, where, field, message, old, newValue, false);
        }
    }

    private ApiDiff() {
    }

    private static int rank(String level) {
        return BREAKING.equals(level) ? 3 : WARNING.equals(level) ? 2 : 1;
    }

    private static Change change(String level, String kind, String endpoint, String where, String field, String message, String old,
                                 String newValue) {
        return new Change(level, kind, endpoint, where, field, message, old, newValue, false);
    }

    /** 比较两份文档,返回按级别、接口、字段排序的差异。 */
    public static List<Change> diff(ApiDoc oldDoc, ApiDoc newDoc) {
        List<Change> out = new ArrayList<>();

        // 1. 按接口标识配对;只在一边出现的,再按"方法+路径"相同配成改名
        Map<String, ApiDoc.Endpoint[]> pairs = new TreeMap<>(ORDER);
        Map<String, ApiDoc.Endpoint> removed = new TreeMap<>(ORDER);
        Map<String, ApiDoc.Endpoint> added = new TreeMap<>(ORDER);
        oldDoc.endpoints().forEach((id, o) -> {
            ApiDoc.Endpoint n = newDoc.endpoints().get(id);
            if (n != null) {
                pairs.put(id, new ApiDoc.Endpoint[] {o, n});
            } else {
                removed.put(id, o);
            }
        });
        newDoc.endpoints().forEach((id, n) -> {
            if (!oldDoc.endpoints().containsKey(id)) {
                added.put(id, n);
            }
        });
        Map<String, ApiDoc.Endpoint> bySig = new LinkedHashMap<>();
        added.values().forEach(n -> bySig.putIfAbsent(signature(n), n));
        Set<String> taken = new java.util.HashSet<>();
        for (ApiDoc.Endpoint o : removed.values()) {
            ApiDoc.Endpoint n = bySig.get(signature(o));
            if (n != null && !taken.contains(n.id())) {
                taken.add(n.id());
                pairs.put(o.id(), new ApiDoc.Endpoint[] {o, n});
                out.add(change(INFO, "endpoint.renamed", o.id(), null, null,
                        "接口标识 " + o.id() + " 改名为 " + n.id() + "(方法和路径不变)", o.id(), n.id()));
                continue;
            }
            out.add(change(BREAKING, "endpoint.removed", o.id(), null, null, "接口被删除(或被隐藏):" + signature(o), signature(o), null));
        }
        for (ApiDoc.Endpoint n : added.values()) {
            if (!taken.contains(n.id())) {
                out.add(change(INFO, "endpoint.added", n.id(), null, null, "新增接口:" + signature(n), null, signature(n)));
            }
        }

        // 2. 配对的接口逐项比较
        pairs.forEach((id, p) -> diffEndpoint(out, id, p[0], p[1]));

        // 3. 枚举
        diffEnums(out, oldDoc.enums(), newDoc.enums());

        out.sort(Comparator.<Change>comparingInt(c -> -rank(c.level()))
                .thenComparing(c -> nz(c.endpoint()), ORDER)
                .thenComparing(c -> nz(c.field()), ORDER));
        return out;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String signature(ApiDoc.Endpoint e) {
        return String.join(",", e.methods()) + " " + String.join(",", e.paths());
    }

    private static void diffEndpoint(List<Change> out, String id, ApiDoc.Endpoint o, ApiDoc.Endpoint n) {
        for (String m : minus(o.methods(), n.methods())) {
            out.add(change(BREAKING, "endpoint.method.removed", id, null, m, "不再支持 HTTP 方法 " + m, m, null));
        }
        for (String m : minus(n.methods(), o.methods())) {
            out.add(change(INFO, "endpoint.method.added", id, null, m, "新增 HTTP 方法 " + m, null, m));
        }
        for (String p : minus(o.paths(), n.paths())) {
            String now = String.join(",", n.paths());
            out.add(change(BREAKING, "endpoint.path.removed", id, null, p, "路径不再可用:" + p + "(现为 " + now + ")", p, now));
        }
        for (String p : minus(n.paths(), o.paths())) {
            out.add(change(INFO, "endpoint.path.added", id, null, p, "新增路径 " + p, null, p));
        }
        if (changedNonEmpty(o.paramType(), n.paramType())) {
            out.add(change(BREAKING, "endpoint.paramtype.changed", id, null, null,
                    "参数位置 " + o.paramType() + " 变为 " + n.paramType(), o.paramType(), n.paramType()));
        }
        if ("DEPRECATED".equals(n.status()) && !"DEPRECATED".equals(o.status())) {
            out.add(change(WARNING, "endpoint.deprecated", id, null, null, "接口被标记为废弃", o.status(), n.status()));
        }
        if (!o.description().equals(n.description())) {
            out.add(change(INFO, "endpoint.description.changed", id, null, null, "接口说明变化", o.description(), n.description()));
        }
        // 请求头
        n.headers().forEach((name, req) -> {
            Boolean before = o.headers().get(name);
            if (before == null && req) {
                out.add(change(BREAKING, "header.required.added", id, "header", name, "新增必填请求头 " + name, null, name));
            } else if (before == null) {
                out.add(change(INFO, "header.added", id, "header", name, "新增可选请求头 " + name, null, name));
            } else if (!before && req) {
                out.add(change(BREAKING, "header.required.added", id, "header", name, "请求头 " + name + " 由可选变为必填",
                        "optional", "required"));
            } else if (before && !req) {
                out.add(change(INFO, "header.required.removed", id, "header", name, "请求头 " + name + " 由必填变为可选",
                        "required", "optional"));
            }
        });
        o.headers().keySet().forEach(name -> {
            if (!n.headers().containsKey(name)) {
                out.add(change(INFO, "header.removed", id, "header", name, "请求头 " + name + " 不再声明", name, null));
            }
        });
        // 字段
        diffFields(out, id, "request", o.request(), n.request());
        diffFields(out, id, "response", o.response(), n.response());
    }

    private static boolean changedNonEmpty(String a, String b) {
        return !a.equals(b) && !a.isEmpty() && !b.isEmpty();
    }

    private static void diffFields(List<Change> out, String id, String where, Map<String, ApiDoc.Field> o, Map<String, ApiDoc.Field> n) {
        boolean req = "request".equals(where);
        o.forEach((p, of) -> {
            ApiDoc.Field nf = n.get(p);
            if (nf == null) {
                out.add(req ? change(WARNING, "field.removed", id, where, p, "请求字段被删除:" + p, of.dataType(), null)
                        : change(BREAKING, "field.removed", id, where, p, "返回字段被删除:" + p, of.dataType(), null));
                return;
            }
            if (!of.dataType().equals(nf.dataType())) {
                out.add(change(BREAKING, "field.type.changed", id, where, p, "字段类型 " + of.dataType() + " 变为 " + nf.dataType(),
                        of.dataType(), nf.dataType()));
            } else if (changedNonEmpty(of.modelType(), nf.modelType())) {
                out.add(change(BREAKING, "field.type.changed", id, where, p, "字段结构 " + of.modelType() + " 变为 " + nf.modelType(),
                        of.modelType(), nf.modelType()));
            }
            if (req) {
                if (!of.required() && nf.required()) {
                    out.add(change(BREAKING, "field.required.added", id, where, p, "请求字段由可选变为必填", "optional", "required"));
                } else if (of.required() && !nf.required()) {
                    out.add(change(INFO, "field.required.removed", id, where, p, "请求字段由必填变为可选", "required", "optional"));
                }
                if (changedNonEmpty(of.paramType(), nf.paramType())) {
                    out.add(change(BREAKING, "field.paramtype.changed", id, where, p,
                            "参数位置 " + of.paramType() + " 变为 " + nf.paramType(), of.paramType(), nf.paramType()));
                }
                if (!minus(nf.validate(), of.validate()).isEmpty()) {
                    out.add(change(WARNING, "field.validate.changed", id, where, p, "校验规则变严或被修改",
                            String.join(";", of.validate()), String.join(";", nf.validate())));
                } else if (!minus(of.validate(), nf.validate()).isEmpty()) {
                    out.add(change(INFO, "field.validate.relaxed", id, where, p, "校验规则被放宽",
                            String.join(";", of.validate()), String.join(";", nf.validate())));
                }
                if (of.length() > 0 && nf.length() > 0 && nf.length() < of.length()) {
                    out.add(change(WARNING, "field.length.decreased", id, where, p,
                            "长度上限 " + of.length() + " 缩小为 " + nf.length(), String.valueOf(of.length()), String.valueOf(nf.length())));
                }
            } else if (of.required() && !nf.required()) {
                out.add(change(WARNING, "field.required.removed", id, where, p, "返回字段不再保证一定存在", "required", "optional"));
            }
            if (!of.description().equals(nf.description())) {
                out.add(change(INFO, "field.description.changed", id, where, p, "字段说明变化", of.description(), nf.description()));
            }
        });
        n.forEach((p, nf) -> {
            if (o.containsKey(p)) {
                return;
            }
            if (req && nf.required()) {
                out.add(change(BREAKING, "field.required.added", id, where, p, "新增必填请求字段:" + p, null, nf.dataType()));
            } else {
                out.add(change(INFO, "field.added", id, where, p, "新增" + (req ? "请求" : "返回") + "字段:" + p, null, nf.dataType()));
            }
        });
    }

    private static void diffEnums(List<Change> out, Map<String, List<String>> o, Map<String, List<String>> n) {
        o.forEach((name, ov) -> {
            List<String> nv = n.get(name);
            if (nv == null) {
                out.add(change(BREAKING, "enum.removed", null, "enum", name, "枚举被删除:" + name, String.join(",", ov), null));
                return;
            }
            List<String> rm = minus(ov, nv);
            if (!rm.isEmpty()) {
                out.add(change(BREAKING, "enum.value.removed", null, "enum", name,
                        "枚举 " + name + " 减少了取值:" + String.join(",", rm), String.join(",", rm), null));
            }
            List<String> ad = minus(nv, ov);
            if (!ad.isEmpty()) {
                out.add(change(INFO, "enum.value.added", null, "enum", name,
                        "枚举 " + name + " 新增取值:" + String.join(",", ad), null, String.join(",", ad)));
            }
        });
        n.keySet().forEach(name -> {
            if (!o.containsKey(name)) {
                out.add(change(INFO, "enum.added", null, "enum", name, "新增枚举:" + name, null, null));
            }
        });
    }

    /** 在 a 里、不在 b 里的元素(保持 a 的顺序)。 */
    private static List<String> minus(List<String> a, List<String> b) {
        Set<String> set = new TreeSet<>(b);
        return a.stream().filter(s -> !set.contains(s)).toList();
    }
}
