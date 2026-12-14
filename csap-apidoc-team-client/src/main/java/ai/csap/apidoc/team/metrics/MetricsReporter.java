package ai.csap.apidoc.team.metrics;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 每分钟把 {@link MetricsCollector} 里封口的窗口发给团队版(协议见 docs/design/team-integration.md 3.4、3.5)。
 * 在单独的守护线程里工作,任何失败都不会影响业务;日志里不出现令牌。
 *
 * @author ycf
 * @since 1.6.0
 */
public class MetricsReporter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MetricsReporter.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final String PATH = "/api/open/v1/metrics";
    private static final int BATCH_MINUTES = 10;
    private static final int BATCH_RECORDS = 2000;
    private static final long TIMEOUT_MILLIS = 3000;
    private static final long CLOSE_TIMEOUT_MILLIS = 2000;
    private static final long AUTH_PAUSE_MILLIS = 300_000;
    private static final long UNSUPPORTED_PAUSE_MILLIS = 600_000;
    private static final int WARN_EVERY = 10;

    private final MetricsCollector collector;
    private final String endpoint;
    private final String token;
    private final String service;
    private final String instanceId;
    private final String bootId;
    private final HttpClient client;

    private ScheduledExecutorService scheduler;
    private volatile boolean closed;
    private long pausedUntil;
    private int failures;
    private boolean authWarned;
    private boolean unsupportedWarned;

    public MetricsReporter(MetricsCollector collector, String url, String token, String service, String instanceId) {
        this.collector = collector;
        this.endpoint = url + PATH;
        this.token = token;
        this.service = service;
        this.instanceId = instanceId;
        byte[] random = new byte[8];
        new SecureRandom().nextBytes(random);
        StringBuilder id = new StringBuilder();
        for (byte b : random) {
            id.append(String.format("%02x", b));
        }
        this.bootId = id.toString();
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(TIMEOUT_MILLIS)).build();
    }

    /**
     * 启动后台线程,每分钟第 2–10 秒发送一次。重复调用无效。
     */
    public synchronized void start() {
        if (scheduler != null || closed) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "csap-apidoc-team-metrics");
            t.setDaemon(true);
            return t;
        });
        schedule(ThreadLocalRandom.current().nextLong(2000, 10_000));
        LOG.info("csap-apidoc 接口监控已开启,每分钟上报到团队版(service={}, instanceId={})", service, instanceId);
    }

    private void schedule(long offsetMillis) {
        long now = System.currentTimeMillis();
        long delay = MetricsCollector.MINUTE - now % MetricsCollector.MINUTE + offsetMillis;
        scheduler.schedule(() -> {
            try {
                flush();
            } catch (RuntimeException e) {
                LOG.warn("csap-apidoc 监控上报出现异常: {}", describe(e));
            }
            if (!closed) {
                schedule(offsetMillis);
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    /** 发送已封口的窗口,直到发完或遇到失败。 */
    synchronized void flush() {
        collector.sealClosed(false);
        send(TIMEOUT_MILLIS, Long.MAX_VALUE);
    }

    private void send(long timeoutMillis, long deadline) {
        while (System.currentTimeMillis() >= pausedUntil && System.currentTimeMillis() < deadline) {
            List<MetricsCollector.Window> batch = collector.peek(BATCH_MINUTES, BATCH_RECORDS);
            if (batch.isEmpty() || !post(batch, Math.min(timeoutMillis, deadline - System.currentTimeMillis()))) {
                return;
            }
        }
    }

    /** @return 是否可以继续发下一批 */
    private boolean post(List<MetricsCollector.Window> batch, long timeoutMillis) {
        long dropped = collector.dropped();
        int status;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofMillis(Math.max(1, timeoutMillis)))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body(batch, dropped), StandardCharsets.UTF_8))
                    .build();
            status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException e) {
            fail("连接团队版失败: " + describe(e));
            return false;
        }
        if (status >= 200 && status < 300) {
            collector.remove(batch);
            collector.droppedReported(dropped);
            if (failures > 0 || authWarned || unsupportedWarned) {
                LOG.info("csap-apidoc 监控上报已恢复");
            }
            failures = 0;
            authWarned = false;
            unsupportedWarned = false;
            return true;
        }
        if (status == 401 || status == 403) {
            pausedUntil = System.currentTimeMillis() + AUTH_PAUSE_MILLIS;
            if (!authWarned) {
                authWarned = true;
                LOG.warn("csap-apidoc 监控上报被拒绝(HTTP {}):令牌无效或权限不足,之后每 {} 秒重试一次",
                        status, AUTH_PAUSE_MILLIS / 1000);
            }
        } else if (status == 404) {
            pausedUntil = System.currentTimeMillis() + UNSUPPORTED_PAUSE_MILLIS;
            collector.clearPending();
            if (!unsupportedWarned) {
                unsupportedWarned = true;
                LOG.warn("csap-apidoc 团队版不支持接口监控(需要 1.6 及以上),监控数据丢弃");
            }
        } else if (status >= 400 && status < 500 && status != 408 && status != 409 && status != 429) {
            collector.remove(batch);
            fail("团队版返回 HTTP " + status + ",本批监控数据丢弃");
        } else {
            fail("团队版返回 HTTP " + status);
        }
        return false;
    }

    private void fail(String message) {
        failures++;
        if (failures == 1 || failures % WARN_EVERY == 0) {
            LOG.warn("csap-apidoc 监控上报失败(已连续 {} 次): {};不影响应用运行", failures, message);
        }
    }

    String body(List<MetricsCollector.Window> batch, long dropped) throws IOException {
        Map<Long, List<Object>> windows = new LinkedHashMap<>();
        for (MetricsCollector.Window w : batch) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("method", w.method);
            e.put("path", w.path);
            e.put("count", w.count);
            e.put("s4xx", w.s4xx);
            e.put("s5xx", w.s5xx);
            e.put("sumMicros", w.sumMicros);
            e.put("maxMicros", w.maxMicros);
            int[][] hist = new int[w.hist.length / 2][];
            for (int i = 0; i < hist.length; i++) {
                hist[i] = new int[]{w.hist[i * 2], w.hist[i * 2 + 1]};
            }
            e.put("hist", hist);
            windows.computeIfAbsent(w.minute, k -> new ArrayList<>()).add(e);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("service", service);
        root.put("instanceId", instanceId);
        root.put("bootId", bootId);
        root.put("dropped", dropped);
        List<Object> list = new ArrayList<>();
        windows.forEach((minute, endpoints) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("minute", minute);
            m.put("endpoints", endpoints);
            list.add(m);
        });
        root.put("windows", list);
        return MAPPER.writeValueAsString(root);
    }

    /**
     * 停止线程,把剩下的数据(含当前未满的分钟)补发一次,总共最多 2 秒。
     */
    @Override
    public void close() {
        ScheduledExecutorService s;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            s = scheduler;
        }
        if (s == null) {
            return;
        }
        s.shutdownNow();
        synchronized (this) {
            collector.sealClosed(true);
            send(CLOSE_TIMEOUT_MILLIS, System.currentTimeMillis() + CLOSE_TIMEOUT_MILLIS);
        }
    }

    private String describe(Throwable e) {
        String m = e.getMessage();
        String text = e.getClass().getSimpleName() + (m == null ? "" : ": " + m);
        return token == null || token.isEmpty() ? text : text.replace(token, "***");
    }
}
