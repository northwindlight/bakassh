package dev.northwind.bakassh;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

/** Headless Pi workload: one foreground delta reader, one or four independent SSH producers. */
public final class ContentionBenchmark {
    private static Object monitor(long h) throws Exception {
        // Allow the same harness to run against the released, class-locked implementation.
        try {
            Method method = NativeTerm.class.getDeclaredMethod("lockFor", long.class);
            return method.invoke(null, h);
        } catch (NoSuchMethodException oldVersion) {
            return NativeTerm.class;
        }
    }

    private static double percentile(long[] sorted, double fraction) {
        return sorted[(int) Math.ceil(sorted.length * fraction) - 1] / 1000.0;
    }

    private static void run(int cols, int rows, String scenario, int count, int frames) throws Exception {
        TerminalWorkload workload = new TerminalWorkload(scenario, cols, rows);
        byte[][] frame = new byte[32][];
        for (int i = 0; i < frame.length; i++) frame[i] = workload.frame(i);
        byte[] setup = workload.setup();
        long[] handles = new long[count];
        long[][] wait = new long[count][frames];
        long[] snapshot = new long[frames];
        CountDownLatch ready = new CountDownLatch(count + 1), go = new CountDownLatch(1);
        FutureTask<?>[] tasks = new FutureTask<?>[count + 1];
        for (int i = 0; i < count; i++) {
            long h = handles[i] = NativeTerm.create(cols, rows);
            if (h == 0) throw new AssertionError("create failed");
            NativeTerm.pushBytes(h, setup, setup.length);
            Object lock = monitor(h);
            long[] samples = wait[i];
            tasks[i] = new FutureTask<>(() -> {
                ready.countDown();
                go.await();
                for (int k = 0; k < frames; k++) {
                    byte[] bytes = frame[k % frame.length];
                    long start = System.nanoTime();
                    synchronized (lock) {
                        samples[k] = System.nanoTime() - start;
                        NativeTerm.receive(h, bytes, bytes.length, ignored -> {});
                    }
                }
                return null;
            });
        }
        long visible = handles[0];
        Object lock = monitor(visible);
        tasks[count] = new FutureTask<>(() -> {
            int[] moves = new int[128 * 8], damage = new int[rows], row = new int[cols * 5], cursor = new int[4];
            ready.countDown();
            go.await();
            for (int k = 0; k < frames; k++) {
                synchronized (lock) {
                    long start = System.nanoTime();
                    NativeTerm.takeMoveOps(visible, moves);
                    int n = NativeTerm.takeDamageRows(visible, damage);
                    for (int d = 0; d < n; d++) NativeTerm.getRow(visible, damage[d], row);
                    NativeTerm.getCursor(visible, cursor);
                    snapshot[k] = System.nanoTime() - start;
                }
            }
            return null;
        });
        for (FutureTask<?> task : tasks) new Thread(task).start();
        ready.await();
        long start = System.nanoTime();
        go.countDown();
        for (FutureTask<?> task : tasks) task.get();
        double seconds = (System.nanoTime() - start) / 1e9;
        String hash = TerminalWorkload.cellsHash(visible, cols, rows);
        for (long h : handles) {
            if (!hash.equals(TerminalWorkload.cellsHash(h, cols, rows))) throw new AssertionError("divergent sessions");
            NativeTerm.destroy(h);
        }
        long[] waits = new long[count * frames];
        for (int i = 0; i < count; i++) System.arraycopy(wait[i], 0, waits, i * frames, frames);
        Arrays.sort(waits);
        Arrays.sort(snapshot);
        System.out.printf(Locale.ROOT, "%d\t%d\t%s\t%d\t%d\t%.1f\t%.3f\t%.3f\t%.3f\t%.3f\t%.3f\t%.3f\t%s%n",
                cols, rows, scenario, count, frames, count * frames / seconds,
                percentile(waits,.50), percentile(waits,.95), percentile(waits,.99),
                percentile(snapshot,.50), percentile(snapshot,.95), percentile(snapshot,.99), hash);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("cols\trows\tscenario\tsessions\tupdates_per_session\tupdates_per_s\twait_p50_us\twait_p95_us\twait_p99_us\tread_p50_us\tread_p95_us\tread_p99_us\tfinal_sha256");
        for (int repeat = 0; repeat < 4; repeat++)
            for (int[] grid : new int[][] {{80,24},{154,134},{335,307}})
                for (String scenario : new String[] {"scroll","region"})
                    for (int sessions : new int[] {1,4})
                        run(grid[0], grid[1], scenario, sessions, 1536);
    }
}
