package dev.northwind.bakassh;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Exercise the same frame decoder and bitmap-row permutation as TerminalView. */
public final class FrameRegression {
    private static void feed(long h, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        NativeTerm.pushBytes(h, bytes, bytes.length);
    }

    private static void checkFrame(long h, NativeTerm.Frame frame, int[][] cached, boolean full) {
        int rows = cached.length, cols = cached[0].length / 5;
        frame.capture(h, cols, rows, full);
        frame.applyMoves(cached);
        for (int i = 0; i < frame.dirtyCount(); i++) {
            int r = frame.dirty[i];
            System.arraycopy(frame.cells, r * cols * 5, cached[r], 0, cols * 5);
        }
        int[] reference = new int[cols * 5];
        for (int r = 0; r < rows; r++) {
            if (NativeTerm.getRow(h, r, reference) != cols || !Arrays.equals(cached[r], reference))
                throw new AssertionError("snapshot diverged at row " + r);
        }
    }

    private static void scrollbackFrames() {
        int cols = 40, rows = 12;
        long h = NativeTerm.create(cols, rows);
        NativeTerm.Frame frame = new NativeTerm.Frame();
        int[][] cache = new int[rows][cols * 5];
        try {
            for (int r = 0; r < 150; r++) feed(h, "\r\n历史 " + r);
            checkFrame(h, frame, cache, true);
            NativeTerm.scroll(h, 0, 0, 1);
            checkFrame(h, frame, cache, false);
            if (frame.dirtyCount() != 1) throw new AssertionError("one-row scroll repainted overlap");
            NativeTerm.followOutput(h);
            checkFrame(h, frame, cache, false);
            if (frame.dirtyCount() != 1) throw new AssertionError("follow repainted overlap");
            for (int delta : new int[] {4, -2, 3, -1, 5}) NativeTerm.scrollView(h, delta);
            checkFrame(h, frame, cache, false);
            feed(h, "\r\noutput while anchored");
            NativeTerm.scrollView(h, -3);
            checkFrame(h, frame, cache, false);
            NativeTerm.scrollView(h, 512);
            checkFrame(h, frame, cache, false);
            for (int i = 0; i < 300; i++) NativeTerm.scrollView(h, (i % 2 == 0) ? -1 : 1);
            checkFrame(h, frame, cache, false);
            NativeTerm.followOutput(h);
            checkFrame(h, frame, cache, false);
        } finally {
            NativeTerm.destroy(h);
        }
    }

    private static void movesAndLifetime() throws Exception {
        int cols = 40, rows = 12;
        long h = NativeTerm.create(cols, rows);
        NativeTerm.Frame frame = new NativeTerm.Frame();
        int[][] cache = new int[rows][cols * 5];
        try {
            checkFrame(h, frame, cache, true);
            for (int i = 0; i < 160; i++) {
                feed(h, "\033[2;11r\033[11;1H\r\n中" + i + "\033[3;1H\033[2L");
                if (i % 3 == 0) feed(h, "\033[5;1H\033[3M");
                if (i % 5 == 0) checkFrame(h, frame, cache, false);
            }
            feed(h, "\033[r\033[H中\033[1;2H");
            checkFrame(h, frame, cache, false);
            if (frame.cursor[1] != 0 || frame.cursor[4] != '中' || frame.cursor[8] != 2)
                throw new AssertionError("cursor on trailing cell");
            int[] frozen = frame.cells.clone();
            Object lock = NativeTerm.lockFor(h);
            CountDownLatch ready = new CountDownLatch(1);
            long other = NativeTerm.create(cols, rows);
            try {
                FutureTask<String> reply = new FutureTask<>(() -> {
                    ready.countDown();
                    byte[] query = "\033[4;6H\033[6n".getBytes(StandardCharsets.US_ASCII);
                    StringBuilder result = new StringBuilder();
                    NativeTerm.receive(other, query, query.length,
                            b -> result.append(new String(b, StandardCharsets.US_ASCII)));
                    return result.toString();
                });
                synchronized (lock) {
                    new Thread(reply).start();
                    ready.await();
                    if (!"\033[4;6R".equals(reply.get(5, TimeUnit.SECONDS)))
                        throw new AssertionError("independent session reply");
                }
            } finally {
                NativeTerm.destroy(other);
            }
            feed(h, "\033[?1049h\033[Hnew\033[?1049l");
            if (!Arrays.equals(frozen, frame.cells)) throw new AssertionError("snapshot mutated during input");
            checkFrame(h, frame, cache, false);
            NativeTerm.resize(h, 27, 8);
            checkFrame(h, frame, new int[8][27 * 5], false);
            // A view can briefly request the old grid while a resize is pending.
            frame.capture(h, cols, rows, false);
            if (frame.dirtyCount() != rows || frame.columnsAt(7) != 27 || frame.columnsAt(8) != 0)
                throw new AssertionError("mismatched view grid");
        } finally {
            NativeTerm.destroy(h);
        }
        long replacement = NativeTerm.create(cols, rows);
        try {
            NativeTerm.destroy(h);
            feed(h, "late callback");
            frame.capture(h, cols, rows, false);
            if (h == replacement || frame.dirtyCount() != rows || frame.columnsAt(0) != 0 || frame.cursor[2] != 0)
                throw new AssertionError("stale handle alive");
        } finally {
            NativeTerm.destroy(replacement);
        }
    }

    private static void closeDuringReceive() throws Exception {
        long h = NativeTerm.create(40, 12);
        CountDownLatch draining = new CountDownLatch(1), release = new CountDownLatch(1);
        FutureTask<Void> input = new FutureTask<>(() -> {
            byte[] query = "\033[6n".getBytes(StandardCharsets.US_ASCII);
            NativeTerm.receive(h, query, query.length, reply -> {
                draining.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("reply stalled");
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
            });
            return null;
        });
        new Thread(input).start();
        try {
            if (!draining.await(5, TimeUnit.SECONDS)) throw new AssertionError("missing reply");
            CountDownLatch closing = new CountDownLatch(1);
            FutureTask<Void> close = new FutureTask<>(() -> {
                closing.countDown();
                NativeTerm.destroy(h);
                return null;
            });
            new Thread(close).start();
            closing.await();
            // destroy must wait for receive to finish delivering its ordered reply.
            try {
                close.get(50, TimeUnit.MILLISECONDS);
                throw new AssertionError("destroyed terminal while reply was in progress");
            } catch (java.util.concurrent.TimeoutException expected) {
                release.countDown();
            }
            input.get(5, TimeUnit.SECONDS);
            close.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            NativeTerm.destroy(h);
        }
    }

    public static void main(String[] args) throws Exception {
        scrollbackFrames();
        movesAndLifetime();
        closeDuringReceive();
        System.out.println("PASS atomic frame, bidirectional region moves, detached snapshots, session isolation and stale handles");
    }
}
