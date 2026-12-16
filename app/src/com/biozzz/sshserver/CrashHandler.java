package com.biozzz.sshserver;

import android.content.Context;
import android.os.Process;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;

/**
 * 全局异常出口：把完整堆栈写进工作目录的 crash.log + AppLog，然后交给系统默认处理（弹崩溃框）。
 */
public final class CrashHandler implements Thread.UncaughtExceptionHandler {

    private static Context appCtx;
    private static Thread.UncaughtExceptionHandler prev;

    public static void install(Context c) {
        if (prev != null) return;
        appCtx = c.getApplicationContext();
        prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new CrashHandler());
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        try {
            if (appCtx != null) {
                File dir = SshService.workDir(appCtx);
                AppLog.init(dir);
                AppLog.e("crash", "THREAD=" + t.getName() + " " + e, e);
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                FileOutputStream fo = new FileOutputStream(new File(dir, "crash.log"), true);
                try {
                    fo.write((AppLog.now("MM-dd HH:mm:ss") + " THREAD=" + t.getName() + "\n"
                            + sw + "\n").getBytes(StandardCharsets.UTF_8));
                } finally {
                    fo.close();
                }
            }
        } catch (Throwable ignore) { }
        if (prev != null) prev.uncaughtException(t, e);
        else {
            Process.killProcess(Process.myPid());
            System.exit(10);
        }
    }
}