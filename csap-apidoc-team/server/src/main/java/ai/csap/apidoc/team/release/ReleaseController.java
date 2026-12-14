package ai.csap.apidoc.team.release;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import ai.csap.apidoc.team.audit.AuditService;
import ai.csap.apidoc.team.auth.Access;
import ai.csap.apidoc.team.auth.Role;
import ai.csap.apidoc.team.auth.SessionUser;
import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.env.Environments;
import ai.csap.apidoc.team.perm.ApiAcl;
import ai.csap.apidoc.team.perm.DocFilter;
import ai.csap.apidoc.team.perm.Scope;
import ai.csap.apidoc.team.service.ServiceService;

/** 发布记录与忽略清单(契约 team-1.6 第 1 节)。按服务当前所属项目判断权限。 */
@RestController
@RequestMapping("/api/v1")
public class ReleaseController {

    private static final int MAX_RULES = 20_000;

    private final ReleaseService releases;
    private final ServiceService services;
    private final Access access;
    private final AuditService audit;
    private final Environments environments;

    public ReleaseController(ReleaseService releases, ServiceService services, Access access, AuditService audit,
                             Environments environments) {
        this.releases = releases;
        this.services = services;
        this.access = access;
        this.audit = audit;
        this.environments = environments;
    }

    @GetMapping("/releases")
    public Map<String, Object> list(@RequestParam(required = false) Long projectId, @RequestParam(required = false) String env,
                                    @RequestParam(required = false) String service, @RequestParam(required = false) String level,
                                    @RequestParam(required = false) Long from, @RequestParam(required = false) Long to,
                                    @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        SessionUser u = access.user();
        // 列表接口不带 env = 全部环境
        String envKey = env == null || env.isBlank() ? null : environments.require(env).key();
        Scope scope = access.scope(u);
        return releases.list(new ReleaseService.Filter(projectId, envKey, service, level, from, to, access.projectsWith(u, Role.VIEWER),
                scope.deniedServices(), scope.hiddenByService()),
                Math.max(1, page), Math.max(1, Math.min(size, 200)));
    }

    @GetMapping("/releases/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        Map<String, Object> m = new LinkedHashMap<>(load(id));
        List<Map<String, Object>> changes = releases.changes(id);
        List<ApiAcl> hidden = access.scope().hiddenApis((String) m.get("service"));
        if (!hidden.isEmpty()) {
            changes = HiddenEndpoints.filter(changes, hidden);
            m.put("summary", HiddenEndpoints.summary(changes));
        }
        m.put("changes", changes);
        return m;
    }

    @GetMapping("/releases/{id}/snapshot")
    public ResponseEntity<String> snapshot(@PathVariable long id, @RequestParam(defaultValue = "new") String side) {
        Map<String, Object> r = load(id);
        if (!"old".equals(side) && !"new".equals(side)) {
            throw ApiException.validation("side 只能是 old 或 new");
        }
        String body = releases.snapshot(id, "old".equals(side));
        if (body == null) {
            throw ApiException.notFound("快照已被清理");
        }
        List<ApiAcl> hidden = access.scope().hiddenApis((String) r.get("service"));
        if (!hidden.isEmpty()) {
            body = DocFilter.snapshot(body, endpoint -> HiddenEndpoints.hidden(hidden, endpoint));
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + r.get("service") + "-" + r.get("env") + "-" + id + "-" + side + ".snapshot.json\"")
                .body(body);
    }

    private Map<String, Object> load(long id) {
        access.user();
        Map<String, Object> r = releases.get(id);
        Scope scope = access.scope();
        if (r == null || !(scope.admin() || scope.canView((String) r.get("service")))) {
            throw ApiException.notFound("发布记录不存在或无权查看");
        }
        // 全部差异都看不到的记录,按不存在处理
        List<ApiAcl> hidden = scope.hiddenApis((String) r.get("service"));
        if (!hidden.isEmpty() && HiddenEndpoints.filter(releases.changes(id), hidden).isEmpty()) {
            throw ApiException.notFound("发布记录不存在或无权查看");
        }
        return r;
    }

    @GetMapping("/services/{service}/diff-ignore")
    public Map<String, Object> ignore(@PathVariable String service) {
        requireService(service);
        if (!access.scope().hiddenApis(service).isEmpty()) {
            throw ApiException.forbidden("该服务有对你不可见的接口,无法查看忽略清单");
        }
        return releases.ignore(service);
    }

    @PutMapping("/services/{service}/diff-ignore")
    public Map<String, Object> saveIgnore(@PathVariable String service, @RequestBody Map<String, Object> body) {
        ServiceService.Row row = requireService(service);
        if (row.projectId() == null) {
            access.admin();
        } else {
            access.requireServiceRole(service, Role.MAINTAINER);
        }
        if (!(body.get("rules") instanceof String rules) || rules.length() > MAX_RULES) {
            throw ApiException.validation("rules 必须是字符串,且不超过 " + MAX_RULES + " 字");
        }
        try {
            IgnoreRules.parse(rules);
        } catch (IllegalArgumentException e) {
            throw ApiException.validation(e.getMessage());
        }
        String before = (String) releases.ignore(service).get("rules");
        ReleaseService.Recomputed r = releases.saveIgnore(service, rules, access.user().username());
        audit.log("diff_ignore.update").project(row.projectId()).service(service).before(before).after(rules)
                .reason("重算发布记录 " + r.updated() + " 条"
                        + (r.breakingChanged().isEmpty() ? "" : ",破坏性条数变化:" + String.join(", ", r.breakingChanged())))
                .save();
        return releases.ignore(service);
    }

    private ServiceService.Row requireService(String service) {
        access.requireViewService(service);
        ServiceService.Row row = services.get(service);
        if (row == null) {
            throw ApiException.notFound("服务不存在");
        }
        return row;
    }
}
