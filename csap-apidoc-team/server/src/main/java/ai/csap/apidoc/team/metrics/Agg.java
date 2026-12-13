package ai.csap.apidoc.team.metrics;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/** 若干监控记录的合计。 */
final class Agg {

    long count;
    long s4xx;
    long s5xx;
    long sumUs;
    long maxUs;
    final long[] hist = new long[Hist.BUCKETS];

    /** 从带 req_count, s4xx, s5xx, sum_us, max_us, hist 列的当前行累加。 */
    void add(ResultSet rs) throws SQLException {
        count += rs.getLong("req_count");
        s4xx += rs.getLong("s4xx");
        s5xx += rs.getLong("s5xx");
        sumUs += rs.getLong("sum_us");
        maxUs = Math.max(maxUs, rs.getLong("max_us"));
        Hist.addEncoded(hist, rs.getString("hist"));
    }

    /** 5xx 百分比。 */
    double errorRate() {
        return count == 0 ? 0 : s5xx * 100.0 / count;
    }

    /** 分位数(毫秒),不超过实测最大值。 */
    double percentileMs(double q) {
        return Math.min(Hist.percentile(hist, q), maxUs) / 1000.0;
    }

    Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", count);
        m.put("s4xx", s4xx);
        m.put("s5xx", s5xx);
        m.put("errorRate", round(errorRate()));
        m.put("avgMs", round(count == 0 ? 0 : sumUs / 1000.0 / count));
        m.put("p50Ms", round(percentileMs(0.50)));
        m.put("p95Ms", round(percentileMs(0.95)));
        m.put("p99Ms", round(percentileMs(0.99)));
        m.put("maxMs", round(maxUs / 1000.0));
        return m;
    }

    static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
