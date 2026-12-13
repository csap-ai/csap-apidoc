package ai.csap.apidoc.team.metrics;

import java.util.Map;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import ai.csap.apidoc.team.auth.RequestContext;
import ai.csap.apidoc.team.auth.TokenPrincipal;
import ai.csap.apidoc.team.common.ApiException;
import com.fasterxml.jackson.databind.JsonNode;

/** 监控上报(开放接口,REGISTER 令牌;协议见 docs/design/team-integration.md 第 3 节)。 */
@RestController
@RequestMapping("/api/open/v1")
public class MetricsIngestController {

    private final MetricsService metrics;

    public MetricsIngestController(MetricsService metrics) {
        this.metrics = metrics;
    }

    @PostMapping("/metrics")
    public Map<String, Object> report(@RequestBody JsonNode body) {
        TokenPrincipal t = RequestContext.token();
        if (t == null) {
            throw ApiException.unauthorized("缺少令牌");
        }
        if (!"REGISTER".equals(t.scope())) {
            throw ApiException.forbidden("令牌权限不足,需要 REGISTER 范围");
        }
        return metrics.ingest(t, body, System.currentTimeMillis());
    }
}
