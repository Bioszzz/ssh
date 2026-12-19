package com.biozzz.sshserver;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 前台服务（dataSync）：保命用的。
 * ★ 0.0.6：从 specialUse 改成 dataSync —— specialUse 是 API 34 才有的类型，本机 Android 12 不认。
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

    private static final String PID_FILE = "sshd.pid";
    /** 旧进程已经占着端口时沿用的那个进程 pid（0 表示 sshd 在本进程里）。 */
    private static volatile int adoptedPid = 0;

    private SshEngine engine;
    private PowerManager.WakeLock wakeLock;
    private MediaPlayer keepPlayer;
    private MediaSession keepSession;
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
        startKeepAlive();
        enterForeground();
        acquireWake();

        workDir = workDir(this);
        AppLog.init(workDir);
        int port = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(K_PORT, DEFAULT_PORT);
        if (engine == null) engine = new SshEngine();
        boolean sameTarget = activePort == port && activeDir != null
                && activeDir.getAbsolutePath().equals(workDir.getAbsolutePath());
        boolean alive = engine.isRunning() || adoptedPid > 0;
        if (!sameTarget || !alive) {
            stopAdopted();
            startEngine(port, workDir);
        }
        main.removeCallbacks(beatTask);
        main.post(beatTask);
        return START_STICKY;
    }

    private void enterForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (keepPlayer != null) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
            startForeground(NID, n, type);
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

    // ------------------------------------------------------------ 保活音频（0.0.7）
    // 华为实测：忽略电池优化 + 手动管理 + 前台服务 + WakeLock 仍然会被冻结（心跳停）。
    // 华为只给「真的在放音频的媒体应用」豁免（MusicBox 就靠 mediaPlayback 分类活着）。
    // 这里建一个 MediaSession + 用 MediaPlayer 循环播 1 秒极低幅白噪 WAV（±2/32767，听不见，
    // 但 PCM 不是全 0，防止被判成「静音音频」）。不请求 audio focus，不会打断用户正在放的音乐。

    private void startKeepAlive() {
        if (keepPlayer != null) return;
        try {
            if (keepSession == null) {
                keepSession = new MediaSession(this, "SshKeepAlive");
                keepSession.setActive(true);
                keepSession.setPlaybackState(new PlaybackState.Builder()
                        .setState(PlaybackState.STATE_PLAYING, 0, 1f).build());
            }
            File f = new File(getCacheDir(), "keepalive.wav");
            if (!f.isFile() || f.length() < 1000) writeQuietWav(f);
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mp.setDataSource(f.getAbsolutePath());
            mp.setLooping(true);
            mp.prepare();
            mp.start();
            keepPlayer = mp;
            AppLog.i(TAG, "静音保活音频已启动（mediaPlayback）");
        } catch (Throwable t) {
            AppLog.e(TAG, "静音保活音频启动失败", t);
            releaseKeepAlive();
        }
    }

    private void releaseKeepAlive() {
        if (keepPlayer != null) {
            try { keepPlayer.stop(); } catch (Throwable ignore) { }
            try { keepPlayer.release(); } catch (Throwable ignore) { }
            keepPlayer = null;
        }
        if (keepSession != null) {
            try { keepSession.setActive(false); } catch (Throwable ignore) { }
            try { keepSession.release(); } catch (Throwable ignore) { }
            keepSession = null;
        }
    }

    /** 8kHz 单声道 16bit、1 秒、幅度 -2..2/32767 的白噪 WAV。 */
    private static void writeQuietWav(File f) throws IOException {
        int rate = 8000;
        int n = rate;
        int dataLen = n * 2;
        byte[] b = new byte[44 + dataLen];
        writeAscii(b, 0, "RIFF"); putIntLE(b, 4, 36 + dataLen); writeAscii(b, 8, "WAVE");
        writeAscii(b, 12, "fmt "); putIntLE(b, 16, 16); putShortLE(b, 20, 1); putShortLE(b, 22, 1);
        putIntLE(b, 24, rate); putIntLE(b, 28, rate * 2); putShortLE(b, 32, 2); putShortLE(b, 34, 16);
        writeAscii(b, 36, "data"); putIntLE(b, 40, dataLen);
        java.util.Random rnd = new java.util.Random(12345);
        for (int i = 0; i < n; i++) {
            int v = rnd.nextInt(5) - 2;
            b[44 + i * 2] = (byte) (v & 0xFF);
            b[44 + i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        FileOutputStream fo = new FileOutputStream(f);
        try { fo.write(b); } finally { fo.close(); }
    }

    private static void writeAscii(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) b[off + i] = (byte) s.charAt(i);
    }

    private static void putIntLE(byte[] b, int off, int v) {
        b[off] = (byte) v; b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16); b[off + 3] = (byte) (v >> 24);
    }

    private static void putShortLE(byte[] b, int off, int v) {
        b[off] = (byte) v; b[off + 1] = (byte) (v >> 8);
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
                    writePidFile(dir, android.os.Process.myPid(), port);
                } catch (Throwable t) {
                    // 华为在自动更新后可能没杀掉旧进程：旧进程里 sshd 还占着端口，
                    // 新进程启动就会 BindException。确认端口里是「本应用的旧进程 + SSH 服务」后
                    // 直接沿用旧进程，不再重复 bind。
                    if (isBindFailure(t) && adoptExisting(port, dir)) {
                        err = null;
                        activePort = port;
                        activeDir = dir;
                        startedAt = System.currentTimeMillis();
                        AppLog.i(TAG, "端口 " + port + " 上是本应用旧进程 pid=" + adoptedPid
                                + " 的 sshd，已自动沿用旧进程");
                    } else {
                        err = errorText(t);
                        AppLog.e(TAG, "sshd 启动失败", t);
                    }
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

    // ------------------------------------------------------------ 旧进程沿用 / 杀进程

    private static boolean isBindFailure(Throwable t) {
        Throwable c = t;
        for (int d = 0; c != null && d < 8; d++) {
            if (c instanceof java.net.BindException) return true;
            String m = c.getMessage();
            if (m != null && m.contains("Address already in use")) return true;
            if (c.getCause() == c) break;
            c = c.getCause();
        }
        return false;
    }

    /** 端口被占时，确认占用者是不是「本应用的旧进程 + 正在说话的 SSH」。是就沿用。 */
    private boolean adoptExisting(int port, File dir) {
        String pkg = getPackageName();
        int pid = 0;
        int fromFile = readPidFile(dir);
        if (fromFile > 0 && isSameAppPid(fromFile, pkg) && fromFile != android.os.Process.myPid()) {
            pid = fromFile;
        }
        if (pid <= 0) {
            List<Integer> others = otherAppPids(this, pkg);
            if (!others.isEmpty()) pid = others.get(0);
        }
        if (pid <= 0) return false;
        if (!probeSsh(port)) return false;
        adoptedPid = pid;
        writePidFile(dir, pid, port);
        return true;
    }

    private void stopAdopted() {
        int pid = adoptedPid;
        adoptedPid = 0;
        if (pid > 0) {
            killSameAppPid(pid, getPackageName());
            AppLog.i(TAG, "已结束沿用的旧进程 pid=" + pid);
        }
    }

    /** 退出时用：停掉本应用所有进程，包括华为漏杀的旧版本进程。 */
    public static void exitAll(Context c) {
        try {
            c.stopService(new Intent(c, SshService.class));
        } catch (Throwable t) {
            Log.w(TAG, "exitAll stopService: " + t);
        }
        String pkg = c.getPackageName();
        List<Integer> others = otherAppPids(c, pkg);
        for (int i = 0; i < others.size(); i++) {
            killSameAppPidStatic(others.get(i), pkg);
        }
        try { deletePidFile(workDir(c)); } catch (Throwable ignore) { }
    }

    /** 同包名的其它进程（旧版本泄漏的进程等）。先扫 /proc，读不到再问 ActivityManager。 */
    private static List<Integer> otherAppPids(Context c, String pkg) {
        List<Integer> out = new ArrayList<Integer>();
        int self = android.os.Process.myPid();
        try {
            File[] ps = new File("/proc").listFiles();
            if (ps != null) {
                for (File p : ps) {
                    String name = p.getName();
                    boolean digits = name.length() > 0 && name.length() < 8;
                    for (int i = 0; digits && i < name.length(); i++) digits = Character.isDigit(name.charAt(i));
                    if (!digits) continue;
                    int pid;
                    try { pid = Integer.parseInt(name); } catch (Throwable t) { continue; }
                    if (pid == self) continue;
                    String cmd = readCmdline(pid);
                    if (pkg.equals(cmd) || cmd.startsWith(pkg + ":")) out.add(pid);
                }
            }
        } catch (Throwable ignore) { }
        if (out.isEmpty()) {
            try {
                ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
                List<ActivityManager.RunningAppProcessInfo> list = am == null ? null : am.getRunningAppProcesses();
                if (list != null) {
                    for (ActivityManager.RunningAppProcessInfo info : list) {
                        if (info == null || info.pid == self) continue;
                        String n = info.processName;
                        if (n != null && (pkg.equals(n) || n.startsWith(pkg + ":"))) out.add(info.pid);
                    }
                }
            } catch (Throwable ignore) { }
        }
        return out;
    }

    private static String readCmdline(int pid) {
        InputStream in = null;
        try {
            in = new FileInputStream("/proc/" + pid + "/cmdline");
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n <= 0) return "";
            int end = 0;
            while (end < n && buf[end] != 0) end++;
            return new String(buf, 0, end, StandardCharsets.UTF_8).trim();
        } catch (Throwable ignore) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
        }
    }

    private static boolean isSameAppPid(int pid, String pkg) {
        if (pid <= 0 || pid == android.os.Process.myPid()) return false;
        String cmd = readCmdline(pid);
        return pkg.equals(cmd) || cmd.startsWith(pkg + ":");
    }

    private static void killSameAppPid(int pid, String pkg) {
        killSameAppPidStatic(pid, pkg);
    }

    private static void killSameAppPidStatic(int pid, String pkg) {
        if (!isSameAppPid(pid, pkg)) return;
        try {
            android.os.Process.killProcess(pid);
        } catch (Throwable ignore) { }
        try {
            Runtime.getRuntime().exec(new String[]{"kill", "-9", String.valueOf(pid)});
        } catch (Throwable ignore) { }
    }

    /** 连一下 127.0.0.1:port，能读到 SSH 横幅才认为里面确实跑着 sshd。 */
    private static boolean probeSsh(int port) {
        Socket s = new Socket();
        InputStream in = null;
        try {
            s.connect(new InetSocketAddress("127.0.0.1", port), 600);
            s.setSoTimeout(600);
            in = s.getInputStream();
            byte[] buf = new byte[64];
            int n = in.read(buf);
            if (n <= 0) return false;
            String line = new String(buf, 0, n, StandardCharsets.US_ASCII);
            return line.startsWith("SSH-2.0-");
        } catch (Throwable ignore) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    private static void writePidFile(File dir, int pid, int port) {
        if (dir == null) return;
        FileOutputStream fo = null;
        try {
            fo = new FileOutputStream(new File(dir, PID_FILE));
            fo.write((pid + "\n" + port + "\n" + System.currentTimeMillis() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignore) {
        } finally {
            if (fo != null) try { fo.close(); } catch (Throwable ignore) { }
        }
    }

    private static void deletePidFile(File dir) {
        if (dir == null) return;
        try { new File(dir, PID_FILE).delete(); } catch (Throwable ignore) { }
    }

    private static int readPidFile(File dir) {
        if (dir == null) return 0;
        InputStream in = null;
        try {
            File f = new File(dir, PID_FILE);
            if (!f.isFile() || f.length() > 256) return 0;
            in = new FileInputStream(f);
            byte[] buf = new byte[64];
            int n = in.read(buf);
            if (n <= 0) return 0;
            String s = new String(buf, 0, n, StandardCharsets.UTF_8);
            int nl = s.indexOf('\n');
            if (nl >= 0) s = s.substring(0, nl);
            return Integer.parseInt(s.trim());
        } catch (Throwable ignore) {
            return 0;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
        }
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
            if (adoptedPid > 0) text = "端口 " + activePort + " · 沿用旧进程 pid " + adoptedPid;
            else text = "端口 " + activePort + " · " + (activeDir == null ? "" : activeDir.getAbsolutePath());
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
        if (keepSession != null) {
            try {
                b.setStyle(new Notification.MediaStyle().setMediaSession(keepSession.getSessionToken()));
            } catch (Throwable ignore) { }
        }
        return b.build();
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(beatTask);
        AppLog.i(TAG, "服务销毁，停止 sshd");
        releaseKeepAlive();
        stopAdopted();
        if (engine != null) engine.stop();
        if (workDir != null) deletePidFile(workDir);
        running = false;
        starting = false;
        activePort = 0;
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