package ai.csap.apidoc.team.rule;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import ai.csap.apidoc.team.auth.Access;
import ai.csap.apidoc.team.perm.ApiAcl;
import ai.csap.apidoc.team.perm.Scope;
import ai.csap.apidoc.team.change.ChangeService;
import ai.csap.apidoc.team.change.Who;
import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.common.UnifiedDiff;
import ai.csap.apidoc.team.env.Env;
import ai.csap.apidoc.team.env.Environments;

/** 规则读取、历史、差异、回滚。 */
@RestController
@RequestMapping("/api/v1/rules")
public class RuleController {

    private final RuleReader reader;
    private final ChangeService changes;
    private final Access access;
    private final Environments environments;

    public RuleController(RuleReader reader, ChangeService changes, Access access, Environments environments) {
        this.reader = reader;
        this.changes = changes;
        this.access = access;
        this.environments = environments;
    }

    @GetMapping("/{service}")
    public Map<String, Object> items(@PathVariable String service, @RequestParam(required = false) String env) {
        Scope scope = access.requireViewService(service);
        Map<String, Object> out = reader.items(environments.require(env), service);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) out.get("items");
        items.removeIf(m -> !scope.canView(service, (String) m.get("ruleKey")));
        items.forEach(m -> {
            ApiAcl a = scope.acl(service, (String) m.get("ruleKey"));
            m.put("minRole", a == null || a.minRole() == null ? null : a.minRole().name());
            m.put("rulesLocked", a != null && a.rulesLocked());
        });
        return out;
    }

    @GetMapping("/{service}/item")
    public Map<String, Object> item(@PathVariable String service, @RequestParam String key,
                                    @RequestParam(required = false) String env) {
        Scope scope = access.requireViewApi(service, key);
        Env e = environments.require(env);
        RuleReader.Current c = reader.current(e, service, key);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ruleKey", key);
        m.put("rules", c == null ? null : c.rules());
        m.put("version", c == null ? 0 : c.version());
        m.put("openChanges", changes.openChanges(scope, e, service, key));
        return m;
    }

    @GetMapping("/{service}/history")
    public Object history(@PathVariable String service, @RequestParam(required = false) String key,
                          @RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String env) {
        Scope scope = key == null || key.isEmpty() ? access.requireViewService(service) : access.requireViewApi(service, key);
        return reader.history(environments.require(env), service, key, Math.max(1, Math.min(limit, 500)), scope.hiddenKeys(service));
    }

    /** 比较 from 与 to 两条历史记录之后的规则内容;to 省略表示与当前规则比较。 */
    @GetMapping("/{service}/diff")
    public Map<String, Object> diff(@PathVariable String service, @RequestParam String key, @RequestParam long from,
                                    @RequestParam(required = false) Long to, @RequestParam(required = false) String env) {
        access.requireViewApi(service, key);
        Env e = environments.require(env);
        RuleReader.HistoryRow f = reader.historyById(e, service, from);
        if (f == null || !f.ruleKey().equals(key)) {
            throw ApiException.notFound("历史记录不存在: " + from);
        }
        String toRules;
        String toLabel;
        if (to == null) {
            RuleReader.Current c = reader.current(e, service, key);
            toRules = c == null ? null : c.rules();
            toLabel = "current";
        } else {
            RuleReader.HistoryRow t = reader.historyById(e, service, to);
            if (t == null || !t.ruleKey().equals(key)) {
                throw ApiException.notFound("历史记录不存在: " + to);
            }
            toRules = t.after();
            toLabel = "history#" + to;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from);
        m.put("to", to);
        m.put("diff", UnifiedDiff.ofRules(f.after(), toRules, "history#" + from, toLabel));
        return m;
    }

    @PostMapping("/{service}/rollback")
    public Map<String, Object> rollback(@PathVariable String service, @RequestBody Map<String, Object> body,
                                        @RequestParam(required = false) String env) {
        access.requireViewService(service);
        String envKey = env != null && !env.isBlank() ? env : (body.get("env") instanceof String b ? b : null);
        String key = body.get("key") instanceof String s ? s : null;
        if (key == null || key.isBlank() || !(body.get("historyId") instanceof Number id)) {
            throw ApiException.validation("key 和 historyId 必填");
        }
        access.requireViewApi(service, key);
        String reason = body.get("reason") instanceof String r ? r : null;
        return changes.rollback(Who.console(access.user()), environments.require(envKey), service, key, id.longValue(), reason);
    }
}
