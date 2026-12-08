package dev.northwind.bakassh;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** One SSH connection and terminal, independent of any Activity or View. */
final class TerminalSession implements AutoCloseable {
    interface Listener {
        void onData(TerminalSession session);
        void onState(TerminalSession session);
    }

    enum State { CONNECTING, CONNECTED, ENDED, FAILED, CLOSED }

    final String id, endpoint;
    String title;
    boolean unread;
    final AtomicBoolean frameQueued = new AtomicBoolean();
    private final Listener listener;
    private final SshTransport transport = new SshTransport();
    private final PendingResize pendingResize = new PendingResize();
    private final ScheduledExecutorService writer;
    private Thread connector;
    final NativeTerm terminalLock;
    private long handle;
    private int cols, rows;
    private volatile State state = State.CONNECTING;
    private volatile String detail = "正在连接";
    volatile HostKeyRequest hostKeyRequest;
    volatile HostKeyTrust.Changed hostKeyChange;
    float zoomColumns;

    TerminalSession(String id, String title, String endpoint, int cols, int rows,
                    float zoomColumns, Listener listener) {
        this.id = id;
        this.title = title;
        this.endpoint = endpoint;
        this.cols = cols;
        this.rows = rows;
        this.zoomColumns = zoomColumns;
        this.listener = listener;
        handle = NativeTerm.create(cols, rows);
        if (handle == 0) throw new IllegalStateException("无法创建终端");
        terminalLock = NativeTerm.lockFor(handle);
        writer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "ssh-writer-" + id);
            thread.setDaemon(true);
            return thread;
        });
    }

    long handle() { synchronized (terminalLock) { return handle; } }
    State state() { return state; }
    String detail() { return detail; }
    boolean isActive() { return state == State.CONNECTING || state == State.CONNECTED; }

    void connect(String host, int port, String user, String authType, String keyPath,
                 String passphrase, String password, String startup) {
        connect(host, port, user, authType, keyPath, passphrase, password, startup, null);
    }

    void connect(String host, int port, String user, String authType, String keyPath,
                 String passphrase, String password, String startup, HostKeyTrust.Store trustedHosts) {
        connector = new Thread(() -> {
            try {
                int c, r;
                synchronized (terminalLock) { c = cols; r = rows; }
                transport.connect(host, port, user, authType, keyPath, passphrase, password,
                        c, r, new SshTransport.Listener() {
                            @Override public void onBytes(byte[] bytes, int len) {
                                for (int offset = 0; offset < len; ) {
                                    int count = Math.min(NativeTerm.INPUT_CHUNK_SIZE, len - offset);
                                    synchronized (terminalLock) {
                                        if (handle == 0 || !isActive()) return;
                                        NativeTerm.receive(handle, bytes, offset, count,
                                                TerminalSession.this::queueBytes);
                                    }
                                    offset += count;
                                }
                                listener.onData(TerminalSession.this);
                            }
                            @Override public void onStatus(String status) {
                                end(State.ENDED, status.startsWith("channel EOF") ? "会话已结束" : "连接已断开");
                            }
                        }, trustedHosts == null ? null : new HostKeyTrust(host, port, trustedHosts, this::confirmHostKey));
                synchronized (terminalLock) {
                    if (state != State.CONNECTING) return;
                    state = State.CONNECTED;
                    detail = "已连接";
                    if (pendingResize.offer(cols, rows)) execute(this::flushResize);
                }
                listener.onState(this);
                if (startup != null && !startup.isEmpty()) {
                    byte[] command = (startup.endsWith("\n") ? startup : startup + "\n")
                            .getBytes(StandardCharsets.UTF_8);
                    try { writer.schedule(() -> write(command), 1500, TimeUnit.MILLISECONDS); }
                    catch (RejectedExecutionException ignored) { }
                }
            } catch (Exception e) {
                if (e instanceof HostKeyTrust.Changed) hostKeyChange = (HostKeyTrust.Changed) e;
                transport.disconnect();
                end(State.FAILED, "连接失败：" + e.getMessage());
            }
        }, "ssh-connect-" + id);
        connector.setDaemon(true);
        connector.start();
    }

    private boolean confirmHostKey(HostKeyTrust.Challenge challenge) throws InterruptedException {
        HostKeyRequest request = new HostKeyRequest(challenge);
        synchronized (terminalLock) {
            if (!isActive() || Thread.currentThread().isInterrupted()) return false;
            hostKeyRequest = request;
            detail = "等待确认主机指纹";
        }
        listener.onState(this);
        try { return request.await(); }
        finally {
            hostKeyRequest = null;
            if (isActive()) detail = "正在连接";
            listener.onState(this);
        }
    }

    private void end(State next, String message) {
        synchronized (terminalLock) {
            if (!isActive()) return;
            state = next;
            detail = message;
        }
        writer.shutdownNow();
        listener.onState(this);
    }

    void send(byte[] bytes) {
        synchronized (terminalLock) {
            if (handle == 0 || state != State.CONNECTED) return;
            NativeTerm.followOutput(handle);
            NativeTerm.drainOutput(handle, this::queueBytes);
            queueBytes(bytes);
        }
    }

    void scroll(int row, int col, int lines) {
        synchronized (terminalLock) {
            if (handle == 0) return;
            if (state != State.CONNECTED && !NativeTerm.isLocalScroll(handle)) return;
            NativeTerm.scroll(handle, row, col, lines);
            NativeTerm.drainOutput(handle, this::queueBytes);
        }
    }

    boolean click(int row, int col) {
        synchronized (terminalLock) {
            if (handle == 0 || state != State.CONNECTED) return false;
            boolean sent = NativeTerm.click(handle, row, col);
            NativeTerm.drainOutput(handle, this::queueBytes);
            return sent;
        }
    }

    void key(int key, int modifiers) {
        synchronized (terminalLock) {
            if (handle == 0 || state != State.CONNECTED) return;
            NativeTerm.followOutput(handle);
            NativeTerm.keyboardKey(handle, key, modifiers);
            NativeTerm.drainOutput(handle, this::queueBytes);
        }
    }

    void paste(String text) {
        if (state != State.CONNECTED) return;
        // Keep terminal control bytes from terminating a bracketed paste early.
        byte[] payload = text.replace("\u001b", "").replace("\r\n", "\n").replace('\n', '\r')
                .getBytes(StandardCharsets.UTF_8);
        synchronized (terminalLock) {
            if (handle == 0 || state != State.CONNECTED) return;
            NativeTerm.followOutput(handle);
            NativeTerm.startPaste(handle);
            NativeTerm.drainOutput(handle, this::queueBytes);
            queueBytes(payload);
            NativeTerm.endPaste(handle);
            NativeTerm.drainOutput(handle, this::queueBytes);
        }
    }

    void mouse(int row, int col, int button, boolean pressed) {
        synchronized (terminalLock) {
            if (handle == 0 || state != State.CONNECTED) return;
            NativeTerm.mouseMove(handle, row, col, 0);
            NativeTerm.mouseButton(handle, button, pressed, 0);
            NativeTerm.drainOutput(handle, this::queueBytes);
        }
    }

    void resize(int cols, int rows) {
        synchronized (terminalLock) {
            if (handle == 0 || (this.cols == cols && this.rows == rows)) return;
            this.cols = cols;
            this.rows = rows;
            NativeTerm.resize(handle, cols, rows);
            if (isActive() && pendingResize.offer(cols, rows)) execute(this::flushResize);
        }
    }

    private void flushResize() {
        int[] size;
        while (isActive() && (size = pendingResize.poll()) != null) transport.resize(size[0], size[1]);
    }

    private void queueBytes(byte[] bytes) { execute(() -> write(bytes)); }
    private void execute(Runnable task) {
        try { writer.execute(task); } catch (RejectedExecutionException ignored) { }
    }
    private void write(byte[] bytes) {
        if (!isActive()) return;
        try { transport.write(bytes); }
        catch (Exception e) {
            try { end(State.FAILED, "发送失败：" + e.getMessage()); }
            finally { transport.disconnect(); }
        }
    }

    @Override public void close() {
        synchronized (terminalLock) {
            if (state == State.CLOSED) return;
            state = State.CLOSED;
            if (handle != 0) NativeTerm.destroy(handle);
            handle = 0;
        }
        writer.shutdownNow();
        HostKeyRequest request = hostKeyRequest;
        if (request != null) request.answer(false);
        if (connector != null) connector.interrupt();
        // JSch disconnect can wait for network IO; never block the main thread.
        Thread closer = new Thread(transport::disconnect, "ssh-close-" + id);
        closer.setDaemon(true);
        closer.start();
    }
}
