package ai.csap.apidoc.team.metrics;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class MetricsCollectorTest {

    private final AtomicLong now = new AtomicLong(600_000_000L);
    private final MetricsCollector collector = new MetricsCollector(now::get);

    /** 与团队版、Go 客户端同一组黄金值 */
    @Test
    void bucketsMatchTheProtocol() {
        long[] values = {0, 63, 64, 127, 128, 129, 1000, 1_000_000, 4_294_967_295L, Long.MAX_VALUE, -1};
        int[] expected = {0, 63, 64, 127, 128, 128, 317, 954, 1727, 1727, 0};
        for (int i = 0; i < values.length; i++) {
            assertEquals(expected[i], Histogram.index(values[i]), "v=" + values[i]);
        }
    }

    @Test
    void aggregatesPerEndpointAndMinute() {
        collector.record("GET", "/orders/{id:\\d+}", 200, 10_000_000);
        collector.record("GET", "/orders/{id:\\d+}", 404, 10_000_000);
        collector.record("GET", "/orders/{id:\\d+}", 503, 1_000_000_000);
        collector.sealClosed(false);
        assertEquals(0, collector.pendingSize(), "当前分钟还没结束");

        now.addAndGet(60_000);
        collector.record("GET", "/orders/{id:\\d+}", 200, 5_000);
        collector.sealClosed(false);
        List<MetricsCollector.Window> w = collector.peek(10, 100);
        assertEquals(1, w.size());
        assertEquals(600_000_000L, w.get(0).minute);
        assertEquals("/orders/{id}", w.get(0).path);
        assertEquals(3, w.get(0).count);
        assertEquals(1, w.get(0).s4xx);
        assertEquals(1, w.get(0).s5xx);
        assertEquals(1_020_000, w.get(0).sumMicros);
        assertEquals(1_000_000, w.get(0).maxMicros);
        assertArrayEquals(new int[]{Histogram.index(10_000), 2, Histogram.index(1_000_000), 1}, w.get(0).hist);

        collector.sealClosed(true);
        assertEquals(2, collector.pendingSize());
        assertEquals(1, collector.peek(10, 100).get(1).count);
    }

    @Test
    void skipsUnmatchedAndFrameworkRoutes() {
        for (String p : new String[]{null, "/**", "/error", "/csap/apidoc", "/csap/apidoc/{name}", "/devtools/x",
                "/devtools-ui", "/csap-api.html", "/favicon.ico", "/csap-ui/assets/{f}"}) {
            collector.record("GET", p, 200, 1);
        }
        collector.sealClosed(true);
        assertEquals(0, collector.pendingSize());
        assertEquals("/a/{path}/{n}", MetricsCollector.normalize("/a/{*path}/{n:[0-9]{2}}"));
    }

    @Test
    void seriesAreBounded() {
        for (int i = 0; i < MetricsCollector.MAX_SERIES + 20; i++) {
            collector.record("GET", "/p" + i, 200, 1);
        }
        collector.sealClosed(true);
        List<MetricsCollector.Window> all = collector.peek(10, 10_000);
        assertEquals(MetricsCollector.MAX_SERIES + 1, all.size());
        MetricsCollector.Window other = all.stream().filter(x -> "(other)".equals(x.path)).findFirst().get();
        assertEquals(20, other.count);
        assertEquals("*", other.method);
    }

    @Test
    void oldestPendingDataIsDroppedWhenFull() {
        for (int i = 0; i < MetricsCollector.MAX_MINUTES + 5; i++) {
            collector.record("GET", "/a", 200, 1);
            collector.record("GET", "/a", 200, 1);
            now.addAndGet(60_000);
        }
        collector.sealClosed(false);
        assertEquals(MetricsCollector.MAX_MINUTES, collector.pendingSize());
        assertEquals(10, collector.dropped());

        collector.clearPending();
        for (int minute = 0; minute < 12; minute++) {
            for (int i = 0; i < MetricsCollector.MAX_SERIES; i++) {
                collector.record("GET", "/p" + i, 200, 1);
            }
            now.addAndGet(60_000);
        }
        collector.sealClosed(false);
        assertEquals(MetricsCollector.MAX_PENDING, collector.pendingSize());
    }

    @Test
    void concurrentRecordsAreNotLost() throws InterruptedException {
        MetricsCollector real = new MetricsCollector();
        List<Thread> threads = new ArrayList<>();
        AtomicLong stop = new AtomicLong();
        for (int t = 0; t < 8; t++) {
            threads.add(new Thread(() -> {
                for (int i = 0; i < 50_000; i++) {
                    real.record("GET", "/a", 200, 1000);
                }
            }));
        }
        Thread sealer = new Thread(() -> {
            while (stop.get() == 0) {
                real.sealClosed(true);
            }
        });
        threads.forEach(Thread::start);
        sealer.start();
        for (Thread t : threads) {
            t.join();
        }
        stop.set(1);
        sealer.join();
        real.sealClosed(true);
        long total = 0;
        while (real.pendingSize() > 0) {
            List<MetricsCollector.Window> batch = real.peek(60, 5000);
            total += batch.stream().mapToLong(w -> w.count).sum();
            real.remove(batch);
        }
        assertEquals(400_000, total + real.dropped());
    }
}
