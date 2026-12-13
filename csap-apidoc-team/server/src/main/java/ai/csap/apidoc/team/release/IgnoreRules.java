package ai.csap.apidoc.team.release;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 忽略清单,写法与匹配方式同 Go {@code csap-apidoc-go/apidiff/ignore.go}。 */
public final class IgnoreRules {

    /** 与 Go strings.Fields 一致的空白字符(含全角空格等 Unicode 空白)。 */
    private static final Pattern SPACE = Pattern.compile("[\\t\\n\\u000B\\f\\r \\u0085\\u00A0\\p{Z}]+");

    public record Rule(String endpoint, String kind, String field) {
    }

    private IgnoreRules() {
    }

    /** @throws IllegalArgumentException 某一行超过三段,message 带行号 */
    public static List<Rule> parse(String text) {
        List<Rule> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int hash = line.indexOf('#');
            if (hash >= 0) {
                line = line.substring(0, hash);
            }
            List<String> f = SPACE.splitAsStream(line).filter(s -> !s.isEmpty()).toList();
            if (f.isEmpty()) {
                continue;
            }
            if (f.size() > 3) {
                throw new IllegalArgumentException("忽略清单第 " + (i + 1) + " 行:最多三段(接口 变更类型 字段),实际 " + f.size() + " 段");
            }
            out.add(new Rule(f.get(0), f.size() > 1 ? f.get(1) : "*", f.size() > 2 ? f.get(2) : "*"));
        }
        return out;
    }

    /** 给命中规则的差异打上 ignored。 */
    public static List<ApiDiff.Change> apply(List<ApiDiff.Change> changes, List<Rule> rules) {
        return changes.stream().map(c -> {
            for (Rule r : rules) {
                // 枚举等没有接口的变更,接口段按空串比较,所以只有 * 能命中
                if (glob(r.endpoint(), c.endpoint()) && glob(r.kind(), c.kind()) && glob(r.field(), c.field())) {
                    return c.withIgnored();
                }
            }
            return c;
        }).toList();
    }

    /** 只支持 * 的通配匹配(不回溯,与 Go 一致)。 */
    static boolean glob(String pattern, String value) {
        String s = value == null ? "" : value;
        String[] parts = pattern.split("\\*", -1);
        if (parts.length == 1) {
            return pattern.equals(s);
        }
        if (!s.startsWith(parts[0])) {
            return false;
        }
        s = s.substring(parts[0].length());
        for (int i = 1; i < parts.length - 1; i++) {
            int at = s.indexOf(parts[i]);
            if (at < 0) {
                return false;
            }
            s = s.substring(at + parts[i].length());
        }
        return s.endsWith(parts[parts.length - 1]);
    }
}
