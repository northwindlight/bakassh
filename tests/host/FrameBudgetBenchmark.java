package dev.northwind.bakassh;

import java.util.Arrays;
import java.util.Locale;

/** One real input update followed immediately by one visible frame read. No Android drawing. */
public final class FrameBudgetBenchmark {
    private static double p(long[] values, double percentile) {
        return values[(int) Math.ceil(values.length * percentile) - 1] / 1e6;
    }

    private static void run(int cols, int rows, String scenario) {
        TerminalWorkload workload = new TerminalWorkload(scenario, cols, rows);
        long h = NativeTerm.create(cols, rows);
        NativeTerm.Frame frame = new NativeTerm.Frame();
        byte[][] updates = new byte[32][];
        for (int i = 0; i < updates.length; i++) updates[i] = workload.frame(i);
        long[] total = new long[256], read = new long[total.length];
        try {
            byte[] setup = workload.setup();
            NativeTerm.pushBytes(h, setup, setup.length);
            frame.capture(h, cols, rows, true);
            for (int i = -64; i < total.length; i++) {
                byte[] bytes = updates[i & 31];
                long start = System.nanoTime();
                for (int offset = 0; offset < bytes.length; offset += NativeTerm.INPUT_CHUNK_SIZE)
                    NativeTerm.receive(h, bytes, offset, Math.min(bytes.length - offset, NativeTerm.INPUT_CHUNK_SIZE), b -> {});
                long parsed = System.nanoTime();
                frame.capture(h, cols, rows, false);
                long finished = System.nanoTime();
                if (i >= 0) {
                    read[i] = finished - parsed;
                    total[i] = finished - start;
                }
            }
            Arrays.sort(total);
            Arrays.sort(read);
            System.out.printf(Locale.ROOT, "%d\t%d\t%s\t%.5f\t%.5f\t%.5f\t%.5f\t%.5f\t%.5f%n",
                    cols, rows, scenario, p(total,.5), p(total,.95), p(total,.99), p(read,.5), p(read,.95), p(read,.99));
        } finally {
            NativeTerm.destroy(h);
        }
    }

    public static void main(String[] args) {
        System.out.println("cols\trows\tscenario\tupdate_p50_ms\tupdate_p95_ms\tupdate_p99_ms\tcapture_p50_ms\tcapture_p95_ms\tcapture_p99_ms");
        for (int[] grid : new int[][] {{80,24},{154,134},{335,307}})
            for (String scenario : TerminalWorkload.SCENARIOS) run(grid[0], grid[1], scenario);
    }
}
