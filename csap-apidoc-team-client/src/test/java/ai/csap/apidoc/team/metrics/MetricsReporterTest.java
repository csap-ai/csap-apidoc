package ai.csap.apidoc.team.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import ai.csap.apidoc.team.TeamTestServer;

class MetricsReporterTest {

    private final AtomicLong now = new AtomicLong(600_000_000L);
    private final MetricsCollector collector = new MetricsCollector(now::get);
    private final AtomicInteger status = new AtomicInteger(200);
    private TeamTestServer server;

    private MetricsReporter reporter() throws IOException {
        server = new TeamTestServer();
        server.respond(r -> new TeamTestServer.Resp(status.get(), "{}"));
        return new MetricsReporter(collector, server.url(), "secret-token", "svc", "h:1");
    }

    private void oneRequestLastMinute() {
        collector.record("GET", "/a", 500, 2_000_000);
        now.addAndGet(60_000);
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void sendsClosedWindowsInProtocolFormat() throws Exception {
        MetricsReporter r = reporter();
        oneRequestLastMinute();
        r.flush();
        assertEquals(1, server.requests.size());
        TeamTestServer.Req req = server.requests.get(0);
        assertEquals("/api/open/v1/metrics", req.path);
        assertEquals("Bearer secret-token", req.header("Authorization"));
        JsonNode b = new ObjectMapper().readTree(req.body);
        assertEquals("svc", b.get("service").asText());
        assertEquals("h:1", b.get("instanceId").asText());
        assertTrue(b.get("bootId").asText().matches("[0-9a-f]{16}"));
        assertEquals(600_000_000L, b.at("/windows/0/minute").asLong());
        JsonNode e = b.at("/windows/0/endpoints/0");
        assertEquals("{\"method\":\"GET\",\"path\":\"/a\",\"count\":1,\"s4xx\":0,\"s5xx\":1,\"sumMicros\":2000,"
                + "\"maxMicros\":2000,\"hist\":[[" + Histogram.index(2000) + ",1]]}", e.toString());
        assertEquals(0, collector.pendingSize());
        r.flush();
        assertEquals(1, server.requests.size(), "没有数据不发请求");
    }

    @Test
    void keepsDataOnServerErrorAndUnknownServiceAndResends() throws Exception {
        MetricsReporter r = reporter();
        oneRequestLastMinute();
        for (int code : new int[]{500, 409, 429}) {
            status.set(code);
            r.flush();
            assertEquals(1, collector.pendingSize(), "HTTP " + code);
        }
        status.set(200);
        r.flush();
        assertEquals(0, collector.pendingSize());
    }

    @Test
    void dropsBadBatchAndPausesOnAuthOrOldServer() throws Exception {
        MetricsReporter r = reporter();
        oneRequestLastMinute();
        status.set(400);
        r.flush();
        assertEquals(0, collector.pendingSize(), "重发也不会成功的直接丢");

        oneRequestLastMinute();
        status.set(401);
        r.flush();
        r.flush();
        assertEquals(1, collector.pendingSize());
        assertEquals(2, server.requests.size(), "鉴权失败后暂停发送");

        MetricsReporter old = new MetricsReporter(collector, server.url(), "t", "svc", "h:1");
        status.set(404);
        old.flush();
        assertEquals(0, collector.pendingSize());
    }

    @Test
    void unreachableServerNeverThrowsAndCloseIsBounded() throws Exception {
        MetricsReporter r = new MetricsReporter(collector, "http://127.0.0.1:1", "t", "svc", "h:1");
        r.start();
        oneRequestLastMinute();
        r.flush();
        assertEquals(1, collector.pendingSize());
        long start = System.nanoTime();
        r.close();
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
    }

    @Test
    void closeSendsTheUnfinishedMinute() throws Exception {
        MetricsReporter r = reporter();
        r.start();
        collector.record("GET", "/a", 200, 1000);
        r.close();
        assertEquals(1, server.requests.size());
    }
}
