package com.biozzz.sshserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;

/**
 * 前台服务（specialUse）：保命用的。
 *
 * 为什么非得有它：华为按 UID 冻结进程组，Termux 里的 sshd 冻了谁都救不了。
 * 只有进程自己属于一个「前台服务」的 app，系统才会高抬贵手。
 * 服务里同时拿一把 PARTIAL_WAKE_LOCK（只防 CPU 深睡，和前台服务是两回事，都要）。
 *
 * 心跳：每 15 秒往工作目录的 heartbeat.log 写一行。过夜后数一数行数有没有断档，
 * 就知道前台服务到底扛没扛住冻结——别凭感觉说「稳了」。
 */
public class SshService extends Service {

    private static final String TAG = "SshService";
    public static final String ACTION_START = "com.biozzz.sshserver.action.START";
    public static final String ACTION_STOP = "com.biozzz.sshserver.action.STOP";
    public static final String PREFS = "ssh";
    public static final String K_PORT = "port";
    public static final String K_DIR = "dir";
    public static final String K_AUTOSTART = "autoStart";
    public static final int DEFAULT_PORT = 8022;
    public static final String DEFAULT_DIR = "/storage/emulated/0/我的工具/ssh";

    private static final String CH = "ssh";
    private static final int NID = 1001;
    private static final long BEAT_MS = 15000L;

    /** 界面直接读这些静态量 */
    public static volatile boolean running = false;
    public static volatile boolean starting = false;
    public static volatile long startedAt = 0L;
    public static volatile String lastError = null;
    public static volatile int activePort = 0;
    public static volatile File activeDir = null;
    public static volatile long lastBeat = 0L;
    public static volatile int beats = 0;

    private SshEngine engine;
    private PowerManager.WakeLock wakeLock;
    private final Handler main = new Handler(Looper.getMainLooper());
    private File workDir;
    private boolean foreground = false;

    private final Runnable beatTask = new Runnable() {
        @Override public void run() {
            writeBeat();
            main.postDelayed(this, BEAT_MS);
        }
    };

    public static void start(Context c) {
        Intent i = new Intent(c, SshService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    public static void stop(Context c) {
        try {
            c.startService(new Intent(c, SshService.class).setAction(ACTION_STOP));
        } catch (Throwable t) {
            Log.w(TAG, "stop: " + t);
        }
    }

    /** 用户选的「工作目录」（设置里可改，默认 /storage/emulated/0/我的工具/ssh）。 */
    public static File workDir(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String p = sp.getString(K_DIR, DEFAULT_DIR);
        if (p == null || p.trim().isEmpty()) p = DEFAULT_DIR;
        return new File(p.trim());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        workDir = workDir(this);
        AppLog.init(workDir);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(CH, "SSH 服务", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("SSH 服务端运行状态");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        if (engine == null) engine = new SshEngine();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            AppLog.i(TAG, "收到停止请求");
            stopSelf();
            return START_NOT_STICKY;
        }
        enterForeground();
        acquireWake();

        workDir = workDir(this);
        AppLog.init(workDir);
        int port = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(K_PORT, DEFAULT_PORT);
        if (engine == null) engine = new SshEngine();
        if (!engine.isRunning() || activePort != port || activeDir == null
                || !activeDir.getAbsolutePath().equals(workDir.getAbsolutePath())) {
            startEngine(port, workDir);
        }
        main.removeCallbacks(beatTask);
        main.post(beatTask);
        return START_STICKY;
    }

    private void enterForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NID, n);
        }
        foreground = true;
    }

    private void acquireWake() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sshserver:sshd");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
        AppLog.i(TAG, "已获取 PARTIAL_WAKE_LOCK");
    }

    private void startEngine(final int port, final File dir) {
        if (starting) return;
        starting = true;
        running = false;
        lastError = null;
        updateNotification();
        AppLog.i(TAG, "正在启动 sshd，端口 " + port + "，工作目录 " + dir.getAbsolutePath());
        new Thread(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    engine.start(dir, port);
                    activePort = port;
                    activeDir = dir;
                    startedAt = System.currentTimeMillis();
                } catch (Throwable t) {
                    err = errorText(t);
                    AppLog.e(TAG, "sshd 启动失败", t);
                }
                final String fe = err;
                main.post(new Runnable() {
                    @Override public void run() {
                        starting = false;
                        if (fe == null) {
                            running = true;
                            lastError = null;
                            AppLog.i(TAG, "SSH 服务运行中，端口 " + port);
                        } else {
                            running = false;
                            lastError = fe;
                        }
                        updateNotification();
                    }
                });
            }
        }, "ssh-start").start();
    }

    /** 给界面红色提示用的异常摘要：异常链每层都带上，但不要整段堆栈。 */
    private static String errorText(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable c = t;
        int depth = 0;
        while (c != null && depth < 6) {
            if (depth > 0) sb.append("\n  ← ");
            sb.append(c.toString());
            Throwable next = c.getCause();
            if (next == c) break;
            c = next;
            depth++;
        }
        StackTraceElement[] st = t.getStackTrace();
        if (st.length > 0) sb.append(" @ ").append(st[0].getFileName()).append(':').append(st[0].getLineNumber());
        return sb.toString();
    }

    private void writeBeat() {
        try {
            lastBeat = System.currentTimeMillis();
            beats++;
            AppLog.beat(workDir, AppLog.now("MM-dd HH:mm:ss") + " alive beats=" + beats
                    + " running=" + running + " pid=" + android.os.Process.myPid());
        } catch (Throwable ignore) { }
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NID, buildNotification());
        } catch (Throwable ignore) { }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int fl = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, fl);

        Intent stop = new Intent(this, SshService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stop, fl);

        String title, text;
        if (running) {
            title = "SSH 服务运行中";
            text = "端口 " + activePort + " · " + (activeDir == null ? "" : activeDir.getAbsolutePath());
        } else if (starting) {
            title = "SSH 服务启动中…";
            text = "正在拉起 sshd";
        } else if (lastError != null) {
            title = "SSH 服务启动失败";
            text = lastError;
        } else {
            title = "SSH 服务";
            text = "已停止";
        }

        Notification.Builder b = new Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_stat_ssh)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi).build());
        return b.build();
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(beatTask);
        AppLog.i(TAG, "服务销毁，停止 sshd");
        if (engine != null) engine.stop();
        running = false;
        starting = false;
        if (wakeLock != null) {
            try { if (wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignore) { }
            wakeLock = null;
        }
        if (foreground) {
            try { stopForeground(true); } catch (Throwable ignore) { }
            foreground = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}