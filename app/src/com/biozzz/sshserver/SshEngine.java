package com.biozzz.sshserver;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.forward.RejectAllForwardingFilter;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.server.shell.ShellFactory;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

import java.io.File;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Collections;

/**
 * SSH 引擎本体（Apache MINA SSHD）。纯 Java，不碰 android.*，电脑上也能直接跑自测。
 *
 * 所有东西都放在一个「工作目录」里（用户选的，默认 /storage/emulated/0/我的工具/ssh）：
 *   authorized_keys / hostkey_rsa.ser / app.log / heartbeat.log / crash.log
 * 同一个目录也是 shell 的初始目录和 SFTP 的根目录——不藏私有目录。
 *
 * 认证：只认工作目录里 authorized_keys 的公钥（任意用户名）。
 * 主机密钥：RSA 3072，首次启动生成。
 */
public final class SshEngine {

    private static final String TAG = "engine";

    static {
        // MINA SSHD 在 Android 上的两个坑（0.0.1 / 0.0.2 实际踩到，两个属性 Android 都没有）：
        // 1) ServerBuilder 静态初始化 → DefaultAuthorizedKeysAuthenticator → OsUtils.getCurrentUser()
        //    读 System.getProperty("user.name")，空值抛 IllegalArgumentException: No username available；
        // 2) 同一条链 → PublicKeyEntry$LazyDefaultKeysFolderHolder → PathUtils.getUserHomeFolder()
        //    读 System.getProperty("user.home")，空值抛 IllegalArgumentException: No user home。
        // 任一属性为空都会让 ServerBuilder 类初始化失败：第一次 ExceptionInInitializerError，
        // 同进程再访问就变成 NoClassDefFoundError: org.apache.sshd.server.ServerBuilder @ SshServer.java:441。
        // 必须在第一次触碰任何 MINA 类之前补上；类一旦初始化失败，这个进程里就救不回来了。
        try {
            String user = System.getProperty("user.name");
            if (user == null || user.trim().isEmpty()) {
                System.setProperty("user.name", "shell");
            }
            String home = System.getProperty("user.home");
            if (home == null || home.trim().isEmpty()) {
                String tmp = System.getProperty("java.io.tmpdir");
                System.setProperty("user.home",
                        (tmp != null && !tmp.trim().isEmpty()) ? tmp : "/");
            }
        } catch (Throwable ignore) { }
    }

    private SshServer sshd;
    private File workDir;
    private int port;
    private AuthStore auth;

    public synchronized boolean isRunning() {
        return sshd != null && sshd.isStarted();
    }

    public int port() { return port; }

    public synchronized AuthStore auth() { return auth; }

    public void start(File workDir, int port) throws Exception {
        start(workDir, port, "/system/bin/sh");
    }

    /** shellPath 只在电脑 JVM 自测时换掉；Android 上永远是 /system/bin/sh。 */
    public synchronized void start(File workDir, int port, final String shellPath) throws Exception {
        stop();
        this.workDir = workDir;
        this.port = port;
        if (!workDir.isDirectory() && !workDir.mkdirs()) {
            throw new java.io.IOException("建不了工作目录: " + workDir.getAbsolutePath());
        }
        if (!workDir.canWrite()) {
            throw new java.io.IOException("工作目录不可写: " + workDir.getAbsolutePath());
        }
        // MINA 默认 authorized_keys 路径解析会用到 user.home，指向工作目录最合理（静态块里只是兜底）
        try {
            System.setProperty("user.home", workDir.getAbsolutePath());
        } catch (Throwable ignore) { }

        SshServer s = SshServer.setUpDefaultServer();
        s.setHost("0.0.0.0");
        s.setPort(port);
        s.setKeyPairProvider(hostKeyProvider(workDir));

        auth = new AuthStore(new File(workDir, "authorized_keys"));
        s.setPublickeyAuthenticator((username, key, session) -> {
            boolean ok = auth.isAuthorized(key);
            AppLog.i("auth", (ok ? "允许 " : "拒绝 ")
                    + (username == null ? "?" : username) + " "
                    + safeKeyType(key) + " " + safeFp(key));
            return ok;
        });

        final File cwd = workDir;
        s.setShellFactory(new ShellFactory() {
            @Override
            public Command createShell(ChannelSession channel) {
                return new ShellCommand(new String[]{shellPath, "-i"}, cwd, true);
            }
        });
        s.setCommandFactory(new CommandFactory() {
            @Override
            public Command createCommand(ChannelSession channel, String command) {
                AppLog.i("exec", "命令: " + command);
                return new ShellCommand(new String[]{shellPath, "-c", command}, cwd, false);
            }
        });

        s.setSubsystemFactories(Collections.singletonList(new SftpSubsystemFactory()));
        Path root = workDir.toPath();
        s.setFileSystemFactory(new VirtualFileSystemFactory(root));
        // 不做端口转发，减少暴露面
        s.setForwardingFilter(RejectAllForwardingFilter.INSTANCE);

        // 默认 10 分钟空闲断开对「随时连得上」是坑，关掉空闲超时
        CoreModuleProperties.IDLE_TIMEOUT.set(s, Duration.ZERO);

        s.start();
        sshd = s;
        AppLog.i(TAG, "sshd 已监听 0.0.0.0:" + port + "，工作目录 " + workDir.getAbsolutePath());
    }

    public synchronized void stop() {
        SshServer s = sshd;
        sshd = null;
        if (s != null) {
            try {
                s.stop(true);
            } catch (Throwable t) {
                AppLog.e(TAG, "停止 sshd 出错", t);
            }
            AppLog.i(TAG, "sshd 已停止");
        }
    }

    private static SimpleGeneratorHostKeyProvider hostKeyProvider(File workDir) {
        SimpleGeneratorHostKeyProvider kp = new SimpleGeneratorHostKeyProvider(
                new File(workDir, "hostkey_rsa.ser").toPath());
        kp.setAlgorithm("RSA");
        kp.setKeySize(3072);
        kp.setOverwriteAllowed(false);
        kp.setStrictFilePermissions(false);
        return kp;
    }

    /** 主机公钥指纹；没生成过就顺手生成。会读文件，别在 UI 线程调。 */
    public static String hostFingerprint(File workDir) {
        try {
            if (!workDir.isDirectory()) workDir.mkdirs();
            SimpleGeneratorHostKeyProvider kp = hostKeyProvider(workDir);
            Iterable<KeyPair> it = kp.loadKeys(null);
            for (KeyPair k : it) {
                PublicKey pub = k.getPublic();
                return KeyUtils.getKeyType(pub) + " " + KeyUtils.getFingerPrint(pub);
            }
        } catch (Throwable t) {
            return "计算失败: " + t;
        }
        return "未知";
    }

    private static String safeKeyType(PublicKey k) {
        try { return String.valueOf(KeyUtils.getKeyType(k)); } catch (Throwable t) { return "?"; }
    }

    private static String safeFp(PublicKey k) {
        try { return KeyUtils.getFingerPrint(k); } catch (Throwable t) { return "?"; }
    }
}