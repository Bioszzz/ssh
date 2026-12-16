package com.biozzz.sshserver;

import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;

/**
 * 一条 SSH 会话对应的本地进程（/system/bin/sh）。
 * 不用 MINA 自带的 ProcessShellFactory，是为了把 HOME / PATH / 工作目录 设成我们想要的，
 * 并且让客户端断开时确保子进程被杀掉（不然会留一堆 sh 僵尸）。
 */
public final class ShellCommand implements Command {

    private final String[] argv;
    private final File cwd;
    private final boolean loginShell;

    private InputStream in;
    private OutputStream out;
    private OutputStream err;
    private ExitCallback cb;
    private Process proc;
    private volatile boolean destroyed;

    public ShellCommand(String[] argv, File cwd, boolean loginShell) {
        this.argv = argv;
        this.cwd = cwd;
        this.loginShell = loginShell;
    }

    @Override public void setInputStream(InputStream in) { this.in = in; }
    @Override public void setOutputStream(OutputStream out) { this.out = out; }
    @Override public void setErrorStream(OutputStream err) { this.err = err; }
    @Override public void setExitCallback(ExitCallback cb) { this.cb = cb; }

    @Override
    public void start(ChannelSession channel, Environment env) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(cwd);
        Map<String, String> e = pb.environment();
        if (e == null) throw new IOException("拿不到环境变量表");
        e.put("HOME", cwd.getAbsolutePath());
        e.put("PWD", cwd.getAbsolutePath());
        e.put("USER", "ssh");
        e.put("LOGNAME", "ssh");
        e.put("SHELL", "/system/bin/sh");
        e.put("PATH", "/system/bin:/system/xbin:/vendor/bin:/product/bin:" + cwd.getAbsolutePath());
        e.put("LANG", "en_US.UTF-8");
        String term = env == null ? null : env.getEnv().get(Environment.ENV_TERM);
        e.put("TERM", term == null ? "xterm-256color" : term);
        if (loginShell) {
            e.put("PS1", "\u001b[32m\\w\u001b[0m $ ");
        }
        try {
            proc = pb.start();
        } catch (IOException ex) {
            AppLog.e("shell", "起进程失败: " + ex);
            if (cb != null) cb.onExit(127, "exec failed: " + ex.getMessage(), false);
            return;
        }
        AppLog.i("shell", (loginShell ? "shell" : "exec") + " 开始: " + join(argv) + " (pid " + pid() + ")");
        final Process p = proc;

        // 客户端 -> 进程 stdin
        Thread tin = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (in != null) {
                        byte[] buf = new byte[4096];
                        int n;
                        OutputStream po = p.getOutputStream();
                        while ((n = in.read(buf)) > 0) {
                            po.write(buf, 0, n);
                            po.flush();
                        }
                    }
                } catch (Throwable ignore) {
                } finally {
                    try { p.getOutputStream().close(); } catch (Throwable ignore) { }
                }
            }
        }, "ssh-in");
        tin.setDaemon(true);
        tin.start();

        pump(p.getInputStream(), out, "ssh-out");
        pump(p.getErrorStream(), err, "ssh-err");

        Thread wait = new Thread(new Runnable() {
            @Override public void run() {
                int code = 0;
                try {
                    code = p.waitFor();
                } catch (Throwable ignore) { }
                AppLog.i("shell", "进程退出 code=" + code + " " + join(argv));
                if (cb != null) cb.onExit(code, null, destroyed);
            }
        }, "ssh-wait");
        wait.setDaemon(true);
        wait.start();
    }

    private void pump(final InputStream src, final OutputStream dst, String name) {
        if (dst == null) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = src.read(buf)) > 0) {
                        dst.write(buf, 0, n);
                        dst.flush();
                    }
                } catch (Throwable ignore) {
                } finally {
                    try { dst.close(); } catch (Throwable ignore) { }
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void destroy(ChannelSession channel) {
        destroyed = true;
        Process p = proc;
        if (p != null) {
            try { p.destroy(); } catch (Throwable ignore) { }
            try { p.destroyForcibly(); } catch (Throwable ignore) { }
        }
        AppLog.i("shell", "会话销毁，已杀子进程");
    }

    private int pid() {
        try {
            // Android 的 Process 没有 pid()（API 24+ 有），反射兜底
            Object r = Process.class.getMethod("pid").invoke(proc);
            return r instanceof Integer ? (Integer) r : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String join(String[] a) {
        StringBuilder sb = new StringBuilder();
        for (String s : a) { if (sb.length() > 0) sb.append(' '); sb.append(s); }
        return sb.toString();
    }
}