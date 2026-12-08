package dev.northwind.bakassh;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * libvterm 的 JNI 接口（实现见 src/main/cpp/libvterm_jni.c）。
 *
 * 事件模型：C 侧累积，Java 侧每帧各取一次 —— 不做逐事件回调，
 * 逐帧一次 JNI 是现代价（这也是我们在 Termux 那边学到的教训：
 * 重绘/交互频率必须和 IO 分片解耦）。
 */
public final class NativeTerm {
    static {
        System.loadLibrary("bakasshterm");
    }

    /** 网格最小 2 列：libvterm 写全宽字符后要推进一列写尾随占位，1 列会越界 panic。 */
    public static final int MIN_COLS = 2;
    public static final int MAX_ROWS = 512;
    static final int INPUT_CHUNK_SIZE = 16 * 1024;
    // Public handles are never-reused IDs. A View may still have an ID after its
    // session closes. Never let that ID resolve to freed or recycled native storage.
    private static final AtomicLong nextId = new AtomicLong(1);
    private static final ConcurrentHashMap<Long, NativeTerm> terminals = new ConcurrentHashMap<>();
    private static final NativeTerm closed = new NativeTerm(0);
    private final byte[] outputBuffer = new byte[8192];
    private long pointer;

    private NativeTerm(long pointer) { this.pointer = pointer; }

    static NativeTerm lockFor(long id) {
        NativeTerm term = terminals.get(id);
        return term == null ? closed : term;
    }

    public static long create(int cols, int rows) {
        NativeTerm term = new NativeTerm(0);
        long id = nextId.getAndIncrement();
        term.pointer = nativeCreate(cols, rows);
        if (term.pointer == 0) return 0;
        try {
            terminals.put(id, term);
            return id;
        } catch (OutOfMemoryError failure) {
            nativeDestroy(term.pointer);
            throw failure;
        }
    }

    public static void destroy(long id) {
        NativeTerm term = lockFor(id);
        synchronized (term) {
            if (term.pointer == 0) return;
            terminals.remove(id);
            nativeDestroy(term.pointer);
            term.pointer = 0;
        }
    }

    private static native long nativeCreate(int cols, int rows);
    private static native void nativeDestroy(long pointer);

    /** UI-owned storage, reused across frames. Only dirty rows in cells are current. */
    static final class Frame {
        final int[] moves = new int[128 * 8];
        final int[] dirty = new int[MAX_ROWS];
        final int[] cursor = new int[9]; // row, resolved lead column, visible, shape, five cell fields
        private final int[] counts = new int[4]; // moves, dirty rows, available columns and rows
        int[] cells = new int[0];

        void capture(long id, int cols, int rows, boolean full) {
            if (cols <= 0 || rows <= 0 || rows > MAX_ROWS) throw new IllegalArgumentException("grid");
            int size = Math.multiplyExact(Math.multiplyExact(cols, rows), 5);
            // A pinch can increase the grid on every frame.
            if (cells.length < size) cells = new int[Math.max(size, cells.length + cells.length / 4)];
            NativeTerm term = lockFor(id);
            synchronized (term) {
                nativeCapture(term.pointer, cols, rows, full, moves, dirty, cells, counts, cursor);
            }
        }

        int dirtyCount() { return counts[1]; }
        int columnsAt(int row) { return row < counts[3] ? counts[2] : 0; }

        // Native emits full-width vertical moves only. Swap references in overlap-safe order;
        // the vacated rows are patched by the damage list after all moves have been applied.
        <T> void applyMoves(T[] cached) {
            for (int i = 0; i < counts[0]; i++) {
                int p = i * 8, dst = moves[p], src = moves[p + 4], length = moves[p + 2] - dst;
                for (int j = 0; j < length; j++) {
                    int k = dst < src ? j : length - 1 - j;
                    T previous = cached[dst + k];
                    cached[dst + k] = cached[src + k];
                    cached[src + k] = previous;
                }
            }
        }
    }

    private static native void nativeCapture(long pointer, int cols, int rows, boolean full,
            int[] moves, int[] dirty, int[] cells, int[] counts, int[] cursor);

    /** 喂原始字节（SSH 通道收到的就是它）。返回后事件已可取。 */
    public static void pushBytes(long h, byte[] data, int len) {
        NativeTerm term = lockFor(h);
        synchronized (term) { pushBytesRange(term.pointer, data, 0, len); }
    }

    private static native void pushBytesRange(long h, byte[] data, int offset, int len);

    /** Queries must be answered when received, before the remote program times
     * out and returns to its shell. The sink queues bytes for the SSH writer. */
    public static void receive(long h, byte[] data, int len, Consumer<byte[]> sink) {
        receive(h, data, 0, len, sink);
    }

    static void receive(long h, byte[] data, int offset, int len, Consumer<byte[]> sink) {
        NativeTerm term = lockFor(h);
        synchronized (term) {
            pushBytesRange(term.pointer, data, offset, len);
            term.drain(sink);
        }
    }

    public static void drainOutput(long h, Consumer<byte[]> sink) {
        NativeTerm term = lockFor(h);
        synchronized (term) { term.drain(sink); }
    }

    private void drain(Consumer<byte[]> sink) {
        int n;
        while ((n = nativeTakeOutput(pointer, outputBuffer)) > 0) sink.accept(Arrays.copyOf(outputBuffer, n));
    }

    public static void resize(long h, int cols, int rows) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeResize(term.pointer, cols, rows); }
    }
    private static native void nativeResize(long h, int cols, int rows);

    /** 搬运事件：每 8 个 int 一组 [destR0,destC0,destR1,destC1, srcR0,srcC0,srcR1,srcC1]，返回组数。 */
    public static int takeMoveOps(long h, int[] out) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeTakeMoveOps(term.pointer, out); }
    }
    private static native int nativeTakeMoveOps(long h, int[] out);

    /** 脏行行号，返回个数。 */
    public static int takeDamageRows(long h, int[] out) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeTakeDamageRows(term.pointer, out); }
    }
    private static native int nativeTakeDamageRows(long h, int[] out);

    /** out = [codepoint, fgRGB, bgRGB, attrs, width]，返回 1 表示有效。 */
    public static int getCell(long h, int row, int col, int[] out) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeGetCell(term.pointer, row, col, out); }
    }
    private static native int nativeGetCell(long h, int row, int col, int[] out);

    /**
     * 整行批量取格（必须批量：逐格 JNI 一整屏要 11,704 次调用，开销比渲染还大）。
     * out 每格 5 个 int [codepoint, fgRGB, bgRGB, attrs, width]，返回格数。
     */
    public static int getRow(long h, int row, int[] out) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeGetRow(term.pointer, row, out); }
    }
    private static native int nativeGetRow(long h, int row, int[] out);

    /** out = [row, col, visible, shape] */
    public static void getCursor(long h, int[] out) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeGetCursor(term.pointer, out); }
    }
    private static native void nativeGetCursor(long h, int[] out);

    /** 终端回给宿主的数据（DSR/OSC 应答等），返回字节数。 */
    public static int takeOutput(long h, byte[] out) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeTakeOutput(term.pointer, out); }
    }
    private static native int nativeTakeOutput(long h, byte[] out);

    /** 鼠标移动（0 基行列）。 */
    public static void mouseMove(long h, int row, int col, int mod) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeMouseMove(term.pointer, row, col, mod); }
    }
    private static native void nativeMouseMove(long h, int row, int col, int mod);

    /** 鼠标按键：4 = 滚轮上，5 = 滚轮下（libvterm 只在应用开启鼠标上报时才真的发序列）。 */
    public static void mouseButton(long h, int button, boolean pressed, int mod) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeMouseButton(term.pointer, button, pressed, mod); }
    }
    private static native void nativeMouseButton(long h, int button, boolean pressed, int mod);

    /** Positive lines: older text. Routes to mouse wheel, alternate-screen keys or local history. */
    public static void scroll(long h, int row, int col, int lines) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeScroll(term.pointer, row, col, lines); }
    }
    private static native void nativeScroll(long h, int row, int col, int lines);
    /** 只滚动本地回滚视图（拖选时用），不会把滚动转发成远端滚轮/方向键。 */
    public static void scrollView(long h, int lines) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeScrollView(term.pointer, lines); }
    }
    private static native void nativeScrollView(long h, int lines);
    /** Returns true only when the application accepts remote mouse clicks. */
    public static boolean click(long h, int row, int col) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeClick(term.pointer, row, col); }
    }
    private static native boolean nativeClick(long h, int row, int col);
    public static boolean hasMouseTracking(long h) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeHasMouseTracking(term.pointer); }
    }
    private static native boolean nativeHasMouseTracking(long h);
    public static void keyboardKey(long h, int key, int modifiers) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeKeyboardKey(term.pointer, key, modifiers); }
    }
    private static native void nativeKeyboardKey(long h, int key, int modifiers);
    public static int getScrollOffset(long h) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeGetScrollOffset(term.pointer); }
    }
    private static native int nativeGetScrollOffset(long h);
    public static int getHistorySize(long h) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeGetHistorySize(term.pointer); }
    }
    private static native int nativeGetHistorySize(long h);
    public static boolean isLocalScroll(long h) {
        NativeTerm term = lockFor(h);
        synchronized (term) { return nativeIsLocalScroll(term.pointer); }
    }
    private static native boolean nativeIsLocalScroll(long h);
    public static void followOutput(long h) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeFollowOutput(term.pointer); }
    }
    private static native void nativeFollowOutput(long h);
    public static void startPaste(long h) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeStartPaste(term.pointer); }
    }
    private static native void nativeStartPaste(long h);
    public static void endPaste(long h) {
        NativeTerm term = lockFor(h);
        synchronized (term) { nativeEndPaste(term.pointer); }
    }
    private static native void nativeEndPaste(long h);
}
