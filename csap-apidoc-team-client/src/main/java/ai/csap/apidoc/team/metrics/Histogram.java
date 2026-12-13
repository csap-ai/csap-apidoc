package ai.csap.apidoc.team.metrics;

/**
 * 耗时直方图分桶(协议见 docs/design/team-integration.md 3.2,与 Go 客户端、团队版一致):
 * 单位微秒,每个 2 的幂区间均分 64 份,取桶中点时相对误差不超过 0.79%。
 *
 * @author ycf
 * @since 1.6.0
 */
public final class Histogram {

    public static final int BUCKETS = 1728;
    public static final long MAX_VALUE = 0xFFFF_FFFFL;

    private Histogram() {
    }

    public static int index(long micros) {
        long v = Math.max(0, Math.min(micros, MAX_VALUE));
        if (v < 64) {
            return (int) v;
        }
        int shift = 63 - Long.numberOfLeadingZeros(v) - 6;
        return shift * 64 + (int) (v >>> shift);
    }
}
