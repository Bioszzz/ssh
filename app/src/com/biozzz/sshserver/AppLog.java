package com.biozzz.sshserver;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 应用日志：内存环形缓冲（界面展示）+ 落盘 app.log（私有目录 ext4，不经 FUSE）。
 * 故意不依赖 android.* ，这样同一份代码能直接在电脑 JVM 上跑引擎自测。
 */
public final class AppLog {

    private static final int MAX_RING = 500;
    private static final long MAX_FILE = 256 * 1024;
    private static final ArrayDeque<String> RING = new ArrayDeque<String>();
    private static File logFile;
    private static int seq = 0;

    private AppLog() { }

    public static synchronized void init(File dir) {
        try {
            if (!dir.exists()) dir.mkdirs();
            logFile = new File(dir, "app.log");
            if (logFile.length() > MAX_FILE) {
                File old = new File(dir, "app.log.1");
                if (old.exists()) old.delete();
                logFile.renameTo(old);
            }
        } catch (Throwable t) {
            logFile = null;
        }
    }

    public static void i(String tag, String msg) { write("I", tag, msg); }
    public static void w(String tag, String msg) { write("W", tag, msg); }
    public static void e(String tag, String msg) { write("E", tag, msg); }

    public static void e(String tag, String msg, Throwable t) {
        write("E", tag, msg + (t == null ? "" : " | " + stack(t)));
    }

    /** 完整异常链 + 堆栈，别只打一行 toString（排查 NoClassDefFoundError 的 cause 全靠它）。 */
    private static String stack(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable c = t;
        int depth = 0;
        while (c != null && depth < 6) {
            if (depth > 0) sb.append("\nCaused by: ");
            sb.append(c.toString());
            StackTraceElement[] st = c.getStackTrace();
            for (int i = 0; i < st.length && i < 24; i++) {
                sb.append("\n    at ").append(st[i]);
            }
            c = c.getCause();
            depth++;
        }
        return sb.toString();
    }

    public static synchronized void write(String level, String tag, String msg) {
        if (msg == null) msg = "null";
        String line = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date())
                + " " + level + "/" + tag + " " + msg;
        RING.addLast(line);
        while (RING.size() > MAX_RING) RING.removeFirst();
        seq++;
        if (logFile != null) {
            FileOutputStream fo = null;
            try {
                fo = new FileOutputStream(logFile, true);
                fo.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignore) {
            } finally {
                if (fo != null) try { fo.close(); } catch (IOException ignore) { }
            }
        }
    }

    /** 变了就说明有新日志；界面据此决定要不要重绘。 */
    public static synchronized int seq() { return seq; }

    public static synchronized String tail() {
        if (RING.isEmpty()) return "（暂无日志）";
        StringBuilder sb = new StringBuilder();
        for (String s : RING) sb.append(s).append('\n');
        return sb.toString().trim();
    }

    /** 心跳日志单独一个文件，专门用来判断「后台有没有被冻」。 */
    public static void beat(File dir, String line) {
        try {
            File f = new File(dir, "heartbeat.log");
            if (f.length() > 32 * 1024) {
                File old = new File(dir, "heartbeat.log.1");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            FileOutputStream fo = new FileOutputStream(f, true);
            try {
                fo.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            } finally {
                fo.close();
            }
        } catch (Throwable ignore) { }
    }

    public static String now(String pattern) {
        return new SimpleDateFormat(pattern, Locale.getDefault()).format(new Date());
    }
}