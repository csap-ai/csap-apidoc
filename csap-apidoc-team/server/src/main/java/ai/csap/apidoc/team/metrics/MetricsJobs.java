package ai.csap.apidoc.team.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 监控数据的定时任务:降采样与清理、告警评估。 */
@Component
public class MetricsJobs {

    private static final Logger log = LoggerFactory.getLogger(MetricsJobs.class);

    private final MetricsService metrics;
    private final MetricsAlerts alerts;

    public MetricsJobs(MetricsService metrics, MetricsAlerts alerts) {
        this.metrics = metrics;
        this.alerts = alerts;
    }

    @Scheduled(initialDelay = 90_000, fixedDelay = 300_000)
    public void rollup() {
        try {
            metrics.rollupAndPurge(System.currentTimeMillis());
        } catch (RuntimeException e) {
            log.warn("监控数据降采样 / 清理失败: {}", e.getMessage());
        }
    }

    @Scheduled(initialDelay = 60_000, fixedRate = 60_000)
    public void evaluate() {
        try {
            alerts.evaluate(System.currentTimeMillis());
        } catch (RuntimeException e) {
            log.warn("监控告警评估失败: {}", e.getMessage());
        }
    }
}
