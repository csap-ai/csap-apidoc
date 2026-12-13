package ai.csap.apidoc.team.release;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import ai.csap.apidoc.team.perm.ApiAcl;

/** 发布记录里按敏感接口过滤。差异里的 {@code endpoint} 是接口标识:规则键(重名时带 #n),没有键时是"方法 路径"。 */
final class HiddenEndpoints {

    private HiddenEndpoints() {
    }

    static boolean hidden(List<ApiAcl> apis, String endpoint) {
        if (endpoint == null) {
            return false;
        }
        String id = endpoint.replaceFirst("#\\d+$", "");
        return apis.stream().anyMatch(a -> a.apiKey().equals(id) || a.methods().stream()
                .anyMatch(m -> a.paths().stream().anyMatch(p -> id.equals(m + " " + p))));
    }

    static List<Map<String, Object>> filter(List<Map<String, Object>> changes, List<ApiAcl> apis) {
        List<Map<String, Object>> out = new ArrayList<>(changes);
        out.removeIf(c -> hidden(apis, (String) c.get("endpoint"))
                // 改名记录里带着新旧两个接口标识
                || ("endpoint.renamed".equals(c.get("kind")) && hidden(apis, (String) c.get("new"))));
        return out;
    }

    static Map<String, Object> summary(List<Map<String, Object>> changes) {
        Map<String, Integer> n = new LinkedHashMap<>();
        for (String k : new String[] {ApiDiff.BREAKING, ApiDiff.WARNING, ApiDiff.INFO, "ignored"}) {
            n.put(k, 0);
        }
        for (Map<String, Object> c : changes) {
            n.merge(Boolean.TRUE.equals(c.get("ignored")) ? "ignored" : String.valueOf(c.get("level")), 1, Integer::sum);
        }
        return new LinkedHashMap<>(n);
    }
}
