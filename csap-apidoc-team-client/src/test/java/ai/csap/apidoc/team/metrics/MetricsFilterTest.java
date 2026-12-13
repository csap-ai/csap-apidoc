package ai.csap.apidoc.team.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class MetricsFilterTest {

    private final MetricsCollector collector = new MetricsCollector();
    private final MetricsFilter filter = new MetricsFilter(collector);

    private static MockHttpServletRequest request() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/orders/42");
        req.setAttribute("org.springframework.web.servlet.HandlerMapping.bestMatchingPattern", "/orders/{id}");
        return req;
    }

    private List<MetricsCollector.Window> windows() {
        collector.sealClosed(true);
        return collector.peek(10, 10);
    }

    @Test
    void recordsRouteAndStatus() throws Exception {
        FilterChain notFound = (q, s) -> ((HttpServletResponse) s).setStatus(404);
        filter.doFilter(request(), new MockHttpServletResponse(), notFound);
        FilterChain boom = (q, s) -> {
            throw new ServletException("boom");
        };
        assertThrows(ServletException.class, () -> filter.doFilter(request(), new MockHttpServletResponse(), boom));
        List<MetricsCollector.Window> w = windows();
        assertEquals(1, w.size());
        assertEquals("/orders/{id}", w.get(0).path, "记路由模式,不记实际路径");
        assertEquals(2, w.get(0).count);
        assertEquals(1, w.get(0).s4xx);
        assertEquals(1, w.get(0).s5xx);
    }

    @Test
    void requestWithoutRouteIsIgnored() throws Exception {
        filter.doFilter(new MockHttpServletRequest("GET", "/nope"), new MockHttpServletResponse(), (q, s) -> { });
        assertEquals(0, windows().size());
    }
}
