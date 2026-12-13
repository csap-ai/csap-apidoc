package ai.csap.apidoc.team.metrics;

/**
 * 对数线性耗时直方图(协议见仓库 docs/design/team-integration.md 3.2,Java、Go 客户端用同一算法):
 * 每个 2 的幂区间均分 64 份,单位微秒,取桶中点时相对误差不超过 0.79%。直方图可直接相加。
 */
public final class Hist {

    public static final int BUCKETS = 1728;
    public static final long MAX_VALUE = 0xFFFF_FFFFL;

    private Hist() {
    }

    public static int index(long micros) {
        long v = Math.max(0, Math.min(micros, MAX_VALUE));
        if (v < 64) {
            return (int) v;
        }
        int shift = 63 - Long.numberOfLeadingZeros(v) - 6;
        return shift * 64 + (int) (v >>> shift);
    }

    /** 桶中点(微秒)。 */
    public static double value(int index) {
        long lower = index;
        long width = 1;
        if (index >= 128) {
            int shift = index / 64 - 1;
            lower = (long) (index - shift * 64) << shift;
            width = 1L << shift;
        }
        return lower + (width - 1) / 2.0;
    }

    /** 分位数(微秒);没有数据返回 0。 */
    public static double percentile(long[] counts, double q) {
        long total = 0;
        for (long c : counts) {
            total += c;
        }
        if (total == 0) {
            return 0;
        }
        long rank = Math.max(1, (long) Math.ceil(q * total - 1e-9));
        long seen = 0;
        for (int i = 0; i < counts.length; i++) {
            seen += counts[i];
            if (seen >= rank) {
                return value(i);
            }
        }
        return value(counts.length - 1);
    }

    /** 库里的写法:{@code 桶号:次数,桶号:次数}。 */
    public static String encode(long[] counts) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] > 0) {
                if (b.length() > 0) {
                    b.append(',');
                }
                b.append(i).append(':').append(counts[i]);
            }
        }
        return b.toString();
    }

    public static void addEncoded(long[] into, String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return;
        }
        int i = 0;
        int n = encoded.length();
        while (i < n) {
            int colon = encoded.indexOf(':', i);
            int end = encoded.indexOf(',', colon);
            if (end < 0) {
                end = n;
            }
            into[Integer.parseInt(encoded, i, colon, 10)] += Long.parseLong(encoded, colon + 1, end, 10);
            i = end + 1;
        }
    }
}
