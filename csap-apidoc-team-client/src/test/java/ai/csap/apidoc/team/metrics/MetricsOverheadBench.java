package ai.csap.apidoc.team.metrics;

import java.util.concurrent.CountDownLatch;

/**
 * 开销测量(不是单元测试,手工运行):每个请求多出的时间 = 两次 System.nanoTime() + 一次 record()。
 *
 * <pre>java -cp target/classes:target/test-classes:(slf4j、jackson 等依赖) ai.csap.apidoc.team.metrics.MetricsOverheadBench</pre>
 */
public final class MetricsOverheadBench {

    private static final int N = 5_000_000;

    private MetricsOverheadBench() {
    }

    public static void main(String[] args) throws InterruptedException {
        MetricsCollector c = new MetricsCollector();
        for (int threads : new int[]{1, 8}) {
            for (String mode : new String[]{"基线(只取两次时间,不记录)", "同一个接口", "不同接口"}) {
                for (int round = 0; round < 3; round++) {
                    long ns = run(mode.startsWith("基线") ? null : c, threads, "同一个接口".equals(mode));
                    if (round == 2) {
                        System.out.printf("%d 线程,%s:每个请求 %.0f ns%n", threads, mode, (double) ns / N);
                    }
                }
            }
        }
    }

    /** @return 每个线程跑 N 次的墙钟时间 */
    private static long run(MetricsCollector c, int threads, boolean same) throws InterruptedException {
        CountDownLatch go = new CountDownLatch(1);
        Thread[] list = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            String route = same ? "/orders/{id}" : "/orders/" + t;
            list[t] = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int i = 0; i < N; i++) {
                    long start = System.nanoTime();
                    long took = System.nanoTime() - start;
                    if (c != null) {
                        c.record("GET", route, 200, took);
                    } else if (took < 0) {
                        System.out.println(route);
                    }
                }
            });
            list[t].start();
        }
        long start = System.nanoTime();
        go.countDown();
        for (Thread t : list) {
            t.join();
        }
        return System.nanoTime() - start;
    }
}
