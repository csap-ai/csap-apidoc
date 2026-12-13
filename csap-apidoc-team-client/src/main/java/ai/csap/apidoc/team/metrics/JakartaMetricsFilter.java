package ai.csap.apidoc.team.metrics;

import java.io.IOException;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;

/**
 * 记录每个请求的耗时和状态码(jakarta.servlet 版,Spring Boot 3)。只读路由模式和状态码,不读参数和内容。
 *
 * @author ycf
 * @since 1.6.0
 */
public class JakartaMetricsFilter implements Filter, Ordered {

    /** Spring MVC 匹配到的路由模式,见 HandlerMapping#BEST_MATCHING_PATTERN_ATTRIBUTE */
    private static final String PATTERN = "org.springframework.web.servlet.HandlerMapping.bestMatchingPattern";

    private final MetricsCollector collector;

    public JakartaMetricsFilter(MetricsCollector collector) {
        this.collector = collector;
    }

    /** 尽量靠外,耗时包含其它过滤器。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest) || !(response instanceof HttpServletResponse)) {
            chain.doFilter(request, response);
            return;
        }
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse res = (HttpServletResponse) response;
        long start = System.nanoTime();
        boolean failed = true;
        try {
            chain.doFilter(request, response);
            failed = false;
        } finally {
            if (!failed && req.isAsyncStarted()) {
                req.getAsyncContext().addListener(new Completion(req, res, start));
            } else {
                record(req, failed ? 500 : res.getStatus(), start);
            }
        }
    }

    private void record(HttpServletRequest req, int status, long start) {
        try {
            Object pattern = req.getAttribute(PATTERN);
            if (pattern != null) {
                collector.record(req.getMethod(), pattern.toString(), status, System.nanoTime() - start);
            }
        } catch (RuntimeException ignore) {
            // 统计出问题不能影响请求
        }
    }

    /** 异步请求在完成时记。 */
    private final class Completion implements AsyncListener {
        private final HttpServletRequest req;
        private final HttpServletResponse res;
        private final long start;
        private boolean error;

        private Completion(HttpServletRequest req, HttpServletResponse res, long start) {
            this.req = req;
            this.res = res;
            this.start = start;
        }

        @Override
        public void onComplete(AsyncEvent event) {
            record(req, error && res.getStatus() < 400 ? 500 : res.getStatus(), start);
        }

        @Override
        public void onTimeout(AsyncEvent event) {
            error = true;
        }

        @Override
        public void onError(AsyncEvent event) {
            error = true;
        }

        @Override
        public void onStartAsync(AsyncEvent event) {
            event.getAsyncContext().addListener(this);
        }
    }
}
