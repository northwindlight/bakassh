package dev.northwind.bakassh;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/** The service owns sessions; Activities borrow a terminal only while visible. */
public final class SessionService extends Service implements TerminalSession.Listener {
    static final String SESSION_ID = "session_id";
    private static final String CHANNEL = "ssh-sessions";
    private static final String CLOSE_ALL = "dev.northwind.bakassh.CLOSE_ALL";
    private static final int NOTIFICATION_ID = 1;
    private static SessionService instance;
    private final LinkedHashMap<String, TerminalSession> sessions = new LinkedHashMap<>();
    /** 每个会话的连接参数（不含密码），用于重新连接和主机列表的运行标记。 */
    private final java.util.HashMap<String, Host> origins = new java.util.HashMap<>();
    private final ArrayList<Listener> listeners = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LocalBinder binder = new LocalBinder();
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean foreground;
    private String selectedId;

    interface Listener {
        void onSessionsChanged();
        void onSessionData(TerminalSession session);
    }
    public final class LocalBinder extends Binder {
        SessionService service() { return SessionService.this; }
    }
    static SessionService current() { return instance; }
    List<TerminalSession> sessions() { return new ArrayList<>(sessions.values()); }
    TerminalSession get(String id) { return sessions.get(id); }
    TerminalSession selected() {
        TerminalSession selected = sessions.get(selectedId);
        if (selected != null) return selected;
        for (TerminalSession item : sessions.values()) selected = item;
        return selected;
    }
    void select(String id) {
        if (!sessions.containsKey(id) || id.equals(selectedId)) return;
        selectedId = id;
        if (foreground) refreshForeground(false);
    }
    void addListener(Listener listener) { if (!listeners.contains(listener)) listeners.add(listener); }
    void removeListener(Listener listener) { listeners.remove(listener); }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "SSH 会话",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("SSH 会话在后台运行时显示");
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && CLOSE_ALL.equals(intent.getAction())) {
            closeAll();
            return START_NOT_STICKY;
        }
        refreshForeground(true);
        stopIfEmpty();
        // TCP connections cannot survive process death. Do not create a misleading empty restart.
        return START_NOT_STICKY;
    }

    /** 后台状态诊断用：前台服务是否已提升、休眠锁是否真的拿到。 */
    boolean foregroundActive() { return foreground; }
    boolean locksHeld() { return wakeLock != null && wakeLock.isHeld(); }

    TerminalSession create(Host host, String keyPath, String passphrase, String password,
                           int cols, int rows, float zoomColumns) {
        TerminalSession session = new TerminalSession(UUID.randomUUID().toString(), host.title(),
                host.user + "@" + host.host + ":" + host.port, cols, rows, zoomColumns, this);
        sessions.put(session.id, session);
        origins.put(session.id, host);
        changed();
        session.connect(host.host, host.port, host.user, host.authType, keyPath, passphrase, password, host.startup,
                new KnownHostsStore(this));
        return session;
    }

    void close(String id) {
        TerminalSession session = sessions.remove(id);
        if (session == null) return;
        origins.remove(id);
        if (id.equals(selectedId)) selectedId = null;
        session.close();
        changed();
    }

    void closeAll() {
        clearSessions();
        changed();
    }

    private void clearSessions() {
        for (TerminalSession session : sessions.values()) session.close();
        sessions.clear();
        origins.clear();
        selectedId = null;
    }

    Host origin(String id) { return origins.get(id); }

    int activeCount() {
        int count = 0;
        for (TerminalSession session : sessions.values()) if (session.isActive()) count++;
        return count;
    }

    /** 某台已保存主机上仍在连接或已连接的会话数。 */
    int activeCount(String hostId) {
        if (hostId == null) return 0;
        int count = 0;
        for (TerminalSession session : sessions.values()) {
            Host origin = origins.get(session.id);
            if (origin != null && hostId.equals(origin.id) && session.isActive()) count++;
        }
        return count;
    }

    /** 重新连接：新会话接替旧会话在列表中的位置和名称，旧会话随后关闭。 */
    void replace(String oldId, TerminalSession next) {
        TerminalSession old = sessions.get(oldId);
        if (old == null || sessions.get(next.id) != next) return;
        next.title = old.title;
        java.util.List<TerminalSession> order = new ArrayList<>(sessions.values());
        sessions.clear();
        for (TerminalSession item : order) {
            if (item == old) sessions.put(next.id, next);
            else if (item != next) sessions.put(item.id, item);
        }
        if (oldId.equals(selectedId)) selectedId = next.id;
        origins.remove(oldId);
        old.close();
        changed();
    }

    void rename(String id, String title) {
        TerminalSession session = sessions.get(id);
        if (session == null || title.trim().isEmpty()) return;
        session.title = title.trim();
        changed();
    }

    @Override public void onData(TerminalSession session) {
        if (!session.frameQueued.compareAndSet(false, true)) return;
        main.post(() -> {
            session.frameQueued.set(false);
            if (sessions.get(session.id) != session) return;
            session.unread = true;
            for (Listener listener : new ArrayList<>(listeners)) listener.onSessionData(session);
        });
    }

    @Override public void onState(TerminalSession session) {
        main.post(() -> { if (sessions.get(session.id) == session) changed(); });
    }

    private void changed() {
        refreshForeground(false);
        for (Listener listener : new ArrayList<>(listeners)) listener.onSessionsChanged();
        stopIfEmpty();
    }

    private void stopIfEmpty() {
        if (sessions.isEmpty()) stopSelf();
    }

    private void refreshForeground(boolean startRequested) {
        int active = 0;
        TerminalSession selected = null;
        TerminalSession latest = null;
        for (TerminalSession session : sessions.values()) {
            if (!session.isActive()) continue;
            active++;
            latest = session;
            if (session.id.equals(selectedId)) selected = session;
        }
        updateLocks(active > 0);
        // A delivered startForegroundService() still needs acknowledgement after a quick failure.
        if (startRequested || active > 0) {
            showNotification(notification(active, selected == null ? latest : selected), startRequested);
        }
        if (active == 0) removeNotification();
    }

    private void removeNotification() {
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foreground = false;
        }
        getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
    }

    @android.annotation.SuppressLint("WakelockTimeout")
    @SuppressWarnings("deprecation")
    private void updateLocks(boolean active) {
        if (active) {
            if (wakeLock == null) {
                PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bakaSSH:sessions");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
            if (wifiLock == null) {
                WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wifi != null) {
                    wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "bakaSSH:sessions");
                    wifiLock.setReferenceCounted(false);
                    wifiLock.acquire();
                }
            }
        } else releaseLocks();
    }

    private void releaseLocks() {
        if (wakeLock != null) { if (wakeLock.isHeld()) wakeLock.release(); wakeLock = null; }
        if (wifiLock != null) { if (wifiLock.isHeld()) wifiLock.release(); wifiLock = null; }
    }

    private void showNotification(Notification notification, boolean startRequested) {
        if (foreground && !startRequested) {
            if (Build.VERSION.SDK_INT < 33 ||
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification);
            }
            return;
        }
        startForeground(NOTIFICATION_ID, notification);
        foreground = true;
    }

    private Notification notification(int active, TerminalSession target) {
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_terminal).setOngoing(true).setSilent(true)
                .setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_SERVICE);
        if (target == null) return builder.setContentTitle(getString(R.string.app_name)).build();

        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(SESSION_ID, target.id);
        int immutable = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent content = PendingIntent.getActivity(this, 0, open, immutable);
        PendingIntent close = PendingIntent.getService(this, 2,
                new Intent(this, SessionService.class).setAction(CLOSE_ALL), immutable);
        return builder.setContentTitle(getString(R.string.sessions_running, active))
                .setContentText("点按返回终端")
                .setContentIntent(content)
                .addAction(0, getString(R.string.sessions_close_all), close).build();
    }

    @Override public void onDestroy() {
        clearSessions();
        releaseLocks();
        removeNotification();
        listeners.clear();
        main.removeCallbacksAndMessages(null);
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
