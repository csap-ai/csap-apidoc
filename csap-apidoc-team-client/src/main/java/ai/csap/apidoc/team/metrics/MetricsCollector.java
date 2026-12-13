package ai.csap.apidoc.team.metrics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * 按接口、按分钟在内存里累计调用次数、错误数和耗时直方图。只记次数和耗时,不接触参数、请求头和内容。
 *
 * <p>内存有上限,与流量无关:最多 {@value #MAX_SERIES} 个接口(超出的合并记为 {@code * (other)}),
 * 待发送最多 {@value #MAX_MINUTES} 分钟且不超过 {@value #MAX_PENDING} 条记录,超出丢最旧的。
 *
 * @author ycf
 * @since 1.6.0
 */
public class MetricsCollector {

    static final long MINUTE = 60_000L;
    static final int MAX_SERIES = 500;
    static final int MAX_MINUTES = 60;
    static final int MAX_PENDING = 5000;
    private static final int MAX_PATH = 256;
    private static final String OTHER_METHOD = "*";
    private static final String OTHER_PATH = "(other)";

    /**
     * 一个接口在一个分钟窗口里的数据。
     */
    public static final class Window {
        final long minute;
        final String method;
        final String path;
        final long count;
        final long s4xx;
        final long s5xx;
        final long sumMicros;
        final long maxMicros;
        /** [桶号, 次数, 桶号, 次数, ...],按桶号升序 */
        final int[] hist;

        Window(long minute, Series s, int[] hist) {
            this.minute = minute;
            this.method = s.method;
            this.path = s.path;
            this.count = s.count;
            this.s4xx = s.s4xx;
            this.s5xx = s.s5xx;
            this.sumMicros = s.sumMicros;
            this.maxMicros = s.maxMicros;
            this.hist = hist;
        }

        public long getMinute() {
            return minute;
        }

        public String getMethod() {
            return method;
        }

        public String getPath() {
            return path;
        }

        public long getCount() {
            return count;
        }
    }

    private static final class Series {
        private final String method;
        private final String path;
        private long minute;
        private long count;
        private long s4xx;
        private long s5xx;
        private long sumMicros;
        private long maxMicros;
        private final int[] buckets = new int[Histogram.BUCKETS];
        private int low = Histogram.BUCKETS;
        private int high = -1;

        private Series(String method, String path) {
            this.method = method;
            this.path = path;
        }
    }

    private final LongSupplier clock;
    /** 路由 → 方法 → 累计;两层是为了记录时不拼接字符串 */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Series>> series = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> normalized = new ConcurrentHashMap<>();
    private final AtomicInteger seriesCount = new AtomicInteger();
    private final Series other = new Series(OTHER_METHOD, OTHER_PATH);
    /** 已封口、等待发送的记录;访问时持有自身的锁 */
    private final ArrayDeque<Window> pending = new ArrayDeque<>();
    private long newestMinute;
    private long dropped;

    public MetricsCollector() {
        this(System::currentTimeMillis);
    }

    MetricsCollector(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * 记录一个完成的请求。
     *
     * @param method        HTTP 方法
     * @param pattern       框架匹配到的路由模式(如 {@code /orders/{id}});null(没匹配到路由)不记
     * @param status        响应状态码
     * @param durationNanos 耗时(纳秒)
     */
    public void record(String method, String pattern, int status, long durationNanos) {
        if (pattern == null || method == null || excluded(pattern)) {
            return;
        }
        Series s = series(method, pattern);
        long micros = Math.max(0, durationNanos / 1000);
        int bucket = Histogram.index(micros);
        synchronized (s) {
            long minute = clock.getAsLong() / MINUTE * MINUTE;
            if (minute > s.minute) {
                seal(s);
                s.minute = minute;
            }
            s.count++;
            if (status >= 500) {
                s.s5xx++;
            } else if (status >= 400) {
                s.s4xx++;
            }
            s.sumMicros += micros;
            s.maxMicros = Math.max(s.maxMicros, micros);
            s.buckets[bucket]++;
            s.low = Math.min(s.low, bucket);
            s.high = Math.max(s.high, bucket);
        }
    }

    /**
     * 文档框架自己的接口、静态资源和错误页不统计。
     */
    static boolean excluded(String p) {
        return p.equals("/**") || p.equals("/error") || p.equals("/favicon.ico") || p.equals("/csap-api.html")
                || p.startsWith("/csap/") || p.startsWith("/csap-ui/") || p.startsWith("/devtools");
    }

    /**
     * {@code {id:\d+}} → {@code {id}},{@code {*path}} → {@code {path}};超长截断。
     */
    static String normalize(String pattern) {
        StringBuilder b = new StringBuilder(pattern.length());
        int i = 0;
        while (i < pattern.length()) {
            char c = pattern.charAt(i);
            if (c != '{') {
                b.append(c);
                i++;
                continue;
            }
            int depth = 1;
            int j = i + 1;
            for (; j < pattern.length() && depth > 0; j++) {
                depth += pattern.charAt(j) == '{' ? 1 : pattern.charAt(j) == '}' ? -1 : 0;
            }
            String name = pattern.substring(i + 1, depth == 0 ? j - 1 : j);
            int colon = name.indexOf(':');
            if (colon >= 0) {
                name = name.substring(0, colon);
            }
            if (name.startsWith("*")) {
                name = name.substring(1);
            }
            b.append('{').append(name).append('}');
            i = j;
        }
        return b.length() > MAX_PATH ? b.substring(0, MAX_PATH) : b.toString();
    }

    private Series series(String method, String pattern) {
        ConcurrentHashMap<String, Series> byMethod = series.get(pattern);
        if (byMethod != null) {
            Series s = byMethod.get(method);
            if (s != null) {
                return s;
            }
        }
        if (seriesCount.get() >= MAX_SERIES) {
            return other;
        }
        String path = normalized.computeIfAbsent(pattern, MetricsCollector::normalize);
        return series.computeIfAbsent(pattern, k -> new ConcurrentHashMap<>()).computeIfAbsent(method, m -> {
            seriesCount.incrementAndGet();
            return new Series(m, path);
        });
    }

    /** 把一个接口当前窗口的数据移到待发送队列。调用方持有 s 的锁。 */
    private void seal(Series s) {
        if (s.count == 0) {
            return;
        }
        int n = 0;
        for (int i = s.low; i <= s.high; i++) {
            if (s.buckets[i] > 0) {
                n++;
            }
        }
        int[] hist = new int[n * 2];
        int at = 0;
        for (int i = s.low; i <= s.high; i++) {
            if (s.buckets[i] > 0) {
                hist[at++] = i;
                hist[at++] = s.buckets[i];
            }
        }
        add(new Window(s.minute, s, hist));
        Arrays.fill(s.buckets, s.low, s.high + 1, 0);
        s.low = Histogram.BUCKETS;
        s.high = -1;
        s.count = 0;
        s.s4xx = 0;
        s.s5xx = 0;
        s.sumMicros = 0;
        s.maxMicros = 0;
    }

    private void add(Window w) {
        synchronized (pending) {
            pending.addLast(w);
            newestMinute = Math.max(newestMinute, w.minute);
            while (pending.size() > MAX_PENDING
                    || !pending.isEmpty() && pending.peekFirst().minute <= newestMinute - MAX_MINUTES * MINUTE) {
                dropped += pending.removeFirst().count;
            }
        }
    }

    /**
     * 把已经结束的分钟封口。
     *
     * @param all 连当前未满的分钟一起封口(只在关闭时用)
     */
    void sealClosed(boolean all) {
        long current = clock.getAsLong() / MINUTE * MINUTE;
        for (Map<String, Series> byMethod : series.values()) {
            for (Series s : byMethod.values()) {
                synchronized (s) {
                    if (all || s.minute < current) {
                        seal(s);
                    }
                }
            }
        }
        synchronized (other) {
            if (all || other.minute < current) {
                seal(other);
            }
        }
    }

    /** 最旧的一批:最多 maxMinutes 个分钟、maxRecords 条;不移出队列。 */
    List<Window> peek(int maxMinutes, int maxRecords) {
        List<Window> out = new ArrayList<>();
        Set<Long> minutes = new java.util.HashSet<>();
        synchronized (pending) {
            for (Window w : pending) {
                if (out.size() >= maxRecords || !minutes.contains(w.minute) && minutes.size() >= maxMinutes) {
                    break;
                }
                minutes.add(w.minute);
                out.add(w);
            }
        }
        return out;
    }

    void remove(List<Window> sent) {
        Set<Window> set = Collections.newSetFromMap(new IdentityHashMap<>());
        set.addAll(sent);
        synchronized (pending) {
            for (Iterator<Window> it = pending.iterator(); it.hasNext(); ) {
                if (set.contains(it.next())) {
                    it.remove();
                }
            }
        }
    }

    void clearPending() {
        synchronized (pending) {
            pending.clear();
            dropped = 0;
        }
    }

    int pendingSize() {
        synchronized (pending) {
            return pending.size();
        }
    }

    long dropped() {
        synchronized (pending) {
            return dropped;
        }
    }

    void droppedReported(long n) {
        synchronized (pending) {
            dropped = Math.max(0, dropped - n);
        }
    }
}
