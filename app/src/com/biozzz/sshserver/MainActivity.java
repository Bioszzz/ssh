package com.biozzz.sshserver;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;

/**
 * 唯一界面：原生 View（不套 WebView），深色配色对齐 MusicBox。
 * 状态、连接信息、工作目录（连接一个目录，不用私有目录）、公钥管理、日志、检查更新。
 */
public class MainActivity extends Activity {

    public static MainActivity inst;

    // MusicBox 同款深色色板
    private static final int C_BG = 0xFF16181D;
    private static final int C_FG = 0xFFE6E8EE;
    private static final int C_DIM = 0xFF8B93A1;
    private static final int C_OK = 0xFF3FB950;
    private static final int C_HOT = 0xFFE5484D;
    private static final int C_GOLD = 0xFFF0B429;
    private static final int C_ACCENT = 0xFF4F9CF9;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences sp;
    private File workDir;
    private AuthStore auth;

    private TextView tvVer, tvStatus, tvSub, tvErr, tvBeat, tvAddr, tvFp, tvHome, tvDirWarn, tvKeyHint, tvLog, tvKeep;
    private TextView btnToggle, btnAddKey, btnUpdate, btnPickDir, btnKeep, btnAppInfo;
    private ImageView btnExit;
    private EditText etPort;
    private LinearLayout keysBox;
    private ScrollView rootScroll, logScroll;
    private String shownErr = null;

    private volatile boolean resumed = false;
    private int lastLogSeq = -1;
    private int tickCount = 0;
    private boolean silentChecked = false;
    private int lastStorageState = -1;

    private final Runnable tickTask = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            tick();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashHandler.install(this);
        inst = this;
        try {
            getWindow().setStatusBarColor(C_BG);
            getWindow().setNavigationBarColor(C_BG);
        } catch (Throwable ignore) { }

        sp = getSharedPreferences(SshService.PREFS, MODE_PRIVATE);
        workDir = SshService.workDir(this);
        AppLog.init(workDir);

        setContentView(R.layout.activity_main);
        tvVer = findViewById(R.id.tvVer);
        tvStatus = findViewById(R.id.tvStatus);
        tvSub = findViewById(R.id.tvSub);
        tvErr = findViewById(R.id.tvErr);
        tvBeat = findViewById(R.id.tvBeat);
        tvAddr = findViewById(R.id.tvAddr);
        tvFp = findViewById(R.id.tvFp);
        tvHome = findViewById(R.id.tvHome);
        tvDirWarn = findViewById(R.id.tvDirWarn);
        tvKeyHint = findViewById(R.id.tvKeyHint);
        tvLog = findViewById(R.id.tvLog);
        tvKeep = findViewById(R.id.tvKeep);
        etPort = findViewById(R.id.etPort);
        btnToggle = findViewById(R.id.btnToggle);
        btnAddKey = findViewById(R.id.btnAddKey);
        btnUpdate = findViewById(R.id.btnUpdate);
        btnPickDir = findViewById(R.id.btnPickDir);
        btnKeep = findViewById(R.id.btnKeep);
        btnAppInfo = findViewById(R.id.btnAppInfo);
        btnExit = findViewById(R.id.btnExit);
        keysBox = findViewById(R.id.keysBox);
        rootScroll = findViewById(R.id.rootScroll);
        logScroll = findViewById(R.id.logScroll);

        tvVer.setText("v" + Updater.current(this));
        etPort.setText(String.valueOf(sp.getInt(SshService.K_PORT, SshService.DEFAULT_PORT)));

        auth = new AuthStore(new File(workDir, "authorized_keys"));

        btnToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggle(); }
        });
        tvErr.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { copyErr(); }
        });
        tvErr.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { copyErr(); return true; }
        });
        // 内层日志 ScrollView 和外层页面 ScrollView 抢手势：手指按在日志里时不让外层拦截，日志才能滑。
        logScroll.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                int a = e.getActionMasked();
                if (a == android.view.MotionEvent.ACTION_DOWN || a == android.view.MotionEvent.ACTION_MOVE) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                } else if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) {
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                }
                return false;
            }
        });
        // 日志不能选中文字（会跟滑动抢手势），长按整段复制到剪贴板
        tvLog.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("ssh-log", AppLog.tail()));
                        toast("运行日志已复制");
                    }
                } catch (Throwable t) {
                    toast("复制失败：" + t);
                }
                return true;
            }
        });
        btnAddKey.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showAddKeyDialog(); }
        });
        btnUpdate.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { Updater.check(MainActivity.this, false); }
        });
        btnPickDir.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showDirDialog(); }
        });
        btnKeep.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { keepAction(); }
        });
        btnAppInfo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openAppSettings(); }
        });
        btnExit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmExit(); }
        });

        showDir();
        refreshKeys();
        refreshAddr();
        refreshFp();
        refreshKeep();

        // 跟 MusicBox 一样：没有「所有文件访问」就跳一次设置页（默认目录在共享存储里，没它写不了）
        ensureStorage();

        if (!silentChecked) {
            silentChecked = true;
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!isFinishing()) Updater.check(MainActivity.this, true);
                }
            }, 1500);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        int st = storageState();
        if (lastStorageState != -1 && st != lastStorageState) {
            // 刚从系统设置页回来，权限可能变了：重新接上日志/公钥/指纹
            File d = SshService.workDir(this);
            if (!d.getAbsolutePath().equals(workDir.getAbsolutePath())) switchWorkDir(d);
            else {
                AppLog.init(d);
                auth = new AuthStore(new File(d, "authorized_keys"));
                refreshFp();
            }
        }
        lastStorageState = st;
        refreshKeys();
        showDir();
        refreshKeep();
        ui.post(tickTask);
    }

    @Override
    protected void onPause() {
        resumed = false;
        ui.removeCallbacks(tickTask);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        ui.removeCallbacks(tickTask);
        if (inst == this) inst = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------ 退出（杀进程）

    /** 参考 MusicBox：右上角电源图标，确认后停服务、结束所有本应用进程，不只是 finish()。 */
    private void confirmExit() {
        new AlertDialog.Builder(this)
                .setTitle("退出 SSH 服务端？")
                .setMessage("会先停掉 sshd、关掉界面并结束应用进程（包括可能残留的旧进程）。\n\n"
                        + "要再用时重新点桌面图标启动即可。")
                .setPositiveButton("退出", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { doExit(); }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void doExit() {
        try {
            SshService.exitAll(this);
        } catch (Throwable t) {
            android.util.Log.w("MainActivity", "exitAll: " + t);
        }
        try {
            finishAndRemoveTask();
        } catch (Throwable t) {
            finish();
        }
        // 给 finishAndRemoveTask 的 binder 事务和 onDestroy 留一点时间，再收本进程
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }, 300);
    }

    // ------------------------------------------------------------ 启动 / 停止

    private void toggle() {
        if (SshService.running || SshService.starting) {
            SshService.stop(this);
            toast("正在停止…");
            return;
        }
        int port;
        try {
            port = Integer.parseInt(etPort.getText().toString().trim());
        } catch (Exception e) {
            toast("端口不是数字");
            return;
        }
        if (port < 1024 || port > 65535) {
            toast("端口要在 1024–65535 之间（1024 以下需要 root）");
            return;
        }
        if (!dirReady()) {
            new AlertDialog.Builder(this)
                    .setTitle("工作目录还写不了")
                    .setMessage("目录：" + workDir.getAbsolutePath()
                            + "\n\n先点「所有文件访问」授权，或者点「更改目录」换一个能写的目录。")
                    .setPositiveButton("所有文件访问", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { openAllFiles(); }
                    })
                    .setNegativeButton("知道了", null)
                    .show();
            return;
        }
        sp.edit().putInt(SshService.K_PORT, port).apply();
        hideKeyboard();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 11);
        }
        try {
            SshService.start(this);
        } catch (Throwable t) {
            Updater.showError(this, "启动失败", String.valueOf(t));
        }
    }

    private void hideKeyboard() {
        try {
            android.view.inputmethod.InputMethodManager im =
                    (android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (im != null && getCurrentFocus() != null) {
                im.hideSoftInputFromWindow(getCurrentFocus().getWindowToken(), 0);
            }
            etPort.clearFocus();
        } catch (Throwable ignore) { }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grant) {
        super.onRequestPermissionsResult(req, perms, grant);
        if (req == 11) {
            boolean ok = grant != null && grant.length > 0 && grant[0] == PackageManager.PERMISSION_GRANTED;
            if (!ok) toast("没给通知权限：服务照跑，但通知栏看不到也点不了停止");
        } else if (req == 12) {
            showDir();
        }
    }

    // ------------------------------------------------------------ 每秒刷新

    private void tick() {
        tickCount++;
        boolean run = SshService.running;
        boolean starting = SshService.starting;
        if (run) {
            tvStatus.setText("● 运行中");
            tvStatus.setTextColor(C_OK);
            long up = Math.max(0, (System.currentTimeMillis() - SshService.startedAt) / 1000);
            tvSub.setText("端口 " + SshService.activePort + " · 已运行 " + hms(up));
            btnToggle.setText("停止服务");
            etPort.setEnabled(false);
        } else if (starting) {
            tvStatus.setText("○ 启动中…");
            tvStatus.setTextColor(C_GOLD);
            tvSub.setText("正在拉起 sshd");
            btnToggle.setText("停止服务");
            etPort.setEnabled(false);
        } else {
            tvStatus.setText("○ 已停止");
            tvStatus.setTextColor(C_DIM);
            tvSub.setText("点下面的按钮启动 sshd");
            btnToggle.setText("启动服务");
            etPort.setEnabled(true);
        }

        String err = SshService.lastError;
        if (err != null && !run) {
            // 只在出现「新的错误文本」时更新并滚到错误处一次；
            // 不能每秒 setText，否则可聚焦的 tvErr 会让 ScrollView 反复滚回它，用户滑不到底部的检查更新。
            if (!err.equals(shownErr)) {
                shownErr = err;
                tvErr.setVisibility(View.VISIBLE);
                tvErr.setText("上次启动失败（点一下复制）：\n" + err);
                rootScroll.post(new Runnable() {
                    @Override public void run() {
                        try {
                            int[] e = new int[2], s = new int[2];
                            tvErr.getLocationInWindow(e);
                            rootScroll.getLocationInWindow(s);
                            int y = rootScroll.getScrollY() + (e[1] - s[1]) - dp(16);
                            rootScroll.smoothScrollTo(0, Math.max(0, y));
                            tvErr.clearFocus();
                        } catch (Throwable ignore) { }
                    }
                });
            }
        } else {
            if (shownErr != null) {
                shownErr = null;
                tvErr.setVisibility(View.GONE);
            }
        }

        if (SshService.lastBeat > 0) {
            long age = Math.max(0, (System.currentTimeMillis() - SshService.lastBeat) / 1000);
            String s = "保活心跳 " + SshService.beats + " 次 · " + age + " 秒前写入";
            if (age > 45) {
                s += "（超过 45 秒没写，可能被系统冻结了）";
                tvBeat.setTextColor(C_GOLD);
            } else {
                tvBeat.setTextColor(C_DIM);
            }
            tvBeat.setText(s);
        } else {
            tvBeat.setTextColor(C_DIM);
            tvBeat.setText("保活心跳：服务未启动");
        }

        if (tickCount % 3 == 1) {
            refreshAddr();
            showDir();
            refreshKeep();
        }

        if (AppLog.seq() != lastLogSeq) {
            lastLogSeq = AppLog.seq();
            tvLog.setText(AppLog.tail());
            logScroll.post(new Runnable() {
                @Override public void run() { logScroll.fullScroll(View.FOCUS_DOWN); }
            });
        }
    }

    private static String hms(long s) {
        return String.format("%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }

    private void copyErr() {
        String s = tvErr.getText() == null ? "" : tvErr.getText().toString();
        if (s.isEmpty()) return;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("ssh-error", s));
                toast("启动失败信息已复制");
            }
        } catch (Throwable t) {
            toast("复制失败：" + t);
        }
    }

    // ------------------------------------------------------------ 地址

    private void refreshAddr() {
        List<String> out = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                List<InterfaceAddress> addrs = ni.getInterfaceAddresses();
                if (addrs == null) continue;
                for (InterfaceAddress ia : addrs) {
                    InetAddress a = ia == null ? null : ia.getAddress();
                    if (!(a instanceof Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    String tag;
                    if (isTailscale(ip)) tag = "Tailscale";
                    else if (a.isSiteLocalAddress()) tag = "局域网";
                    else tag = "其他";
                    out.add(tag + "  " + ip + ":" + runPort());
                }
            }
        } catch (Throwable ignore) { }
        Collections.sort(out, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                boolean ta = a.startsWith("Tailscale"), tb = b.startsWith("Tailscale");
                if (ta != tb) return ta ? -1 : 1;
                return a.compareTo(b);
            }
        });
        if (out.isEmpty()) {
            tvAddr.setText("未检测到网络地址（连上 Wi-Fi 或 Tailscale 再看）");
        } else {
            StringBuilder sb = new StringBuilder();
            for (String s : out) { if (sb.length() > 0) sb.append('\n'); sb.append(s); }
            tvAddr.setText(sb.toString());
        }
    }

    private int runPort() {
        try {
            return Integer.parseInt(etPort.getText().toString().trim());
        } catch (Throwable t) {
            return SshService.DEFAULT_PORT;
        }
    }

    /** 100.64.0.0/10：Tailscale 用的 CGNAT 段 */
    private static boolean isTailscale(String ip) {
        if (ip == null || !ip.startsWith("100.")) return false;
        int dot = ip.indexOf('.', 4);
        if (dot < 0) return false;
        try {
            int second = Integer.parseInt(ip.substring(4, dot));
            return second >= 64 && second <= 127;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------ 工作目录

    private void showDir() {
        tvHome.setText(workDir.getAbsolutePath());
        if (dirReady()) {
            tvDirWarn.setVisibility(View.GONE);
            tvHome.setTextColor(C_ACCENT);
        } else {
            tvDirWarn.setVisibility(View.VISIBLE);
            tvDirWarn.setText("现在写不了这个目录：给本应用「所有文件访问」权限（启动时会自动跳一次设置页），或点下面「更改目录」换个地方。");
            tvHome.setTextColor(C_GOLD);
        }
    }

    private boolean dirReady() {
        try {
            if (!workDir.isDirectory()) workDir.mkdirs();
            return workDir.isDirectory() && workDir.canWrite();
        } catch (Throwable t) {
            return false;
        }
    }

    private void showDirDialog() {
        final EditText ed = new EditText(this);
        ed.setText(workDir.getAbsolutePath());
        ed.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        ed.setTypeface(Typeface.MONOSPACE);
        ed.setTextColor(C_FG);
        ed.setBackgroundResource(R.drawable.bg_input);
        ed.setPadding(dp(10), dp(10), dp(10), dp(10));
        ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ed.setSingleLine(true);

        FrameLayout box = new FrameLayout(this);
        int pad = dp(18);
        box.setPadding(pad, dp(8), pad, 0);
        box.addView(ed, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("工作目录")
                .setMessage("填手机上的绝对路径（例如 /storage/emulated/0/我的工具/ssh）。\n"
                        + "shell / SFTP 的根、authorized_keys、主机密钥、日志都会放这里。")
                .setView(box)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        String p = ed.getText().toString().trim();
                        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
                        if (!p.startsWith("/")) {
                            toast("要填以 / 开头的绝对路径");
                            return;
                        }
                        final File nd = new File(p);
                        sp.edit().putString(SshService.K_DIR, nd.getAbsolutePath()).apply();
                        switchWorkDir(nd);
                        boolean runningNow = SshService.running || SshService.starting;
                        if (runningNow) {
                            toast("目录已保存，正在按新目录重启服务…");
                            SshService.stop(MainActivity.this);
                            ui.postDelayed(new Runnable() {
                                @Override public void run() { SshService.start(MainActivity.this); }
                            }, 1200);
                        } else {
                            if (dirReady()) toast("目录已保存");
                            else toast("已保存，但这个目录现在写不了（先给「所有文件访问」权限）");
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void switchWorkDir(File d) {
        workDir = d;
        try { if (!d.isDirectory()) d.mkdirs(); } catch (Throwable ignore) { }
        AppLog.init(d);
        auth = new AuthStore(new File(d, "authorized_keys"));
        lastLogSeq = -1;
        refreshKeys();
        refreshFp();
        showDir();
    }

    private void refreshFp() {
        final File d = workDir;
        tvFp.setText("计算中…");
        new Thread(new Runnable() {
            @Override public void run() {
                final String fp = SshEngine.hostFingerprint(d);
                ui.post(new Runnable() {
                    @Override public void run() { tvFp.setText(fp); }
                });
            }
        }, "fp").start();
    }

    // ------------------------------------------------------------ 存储权限

    private int storageState() {
        boolean files;
        if (Build.VERSION.SDK_INT >= 30) {
            files = Environment.isExternalStorageManager();
        } else {
            files = checkSelfPermission("android.permission.WRITE_EXTERNAL_STORAGE") == PackageManager.PERMISSION_GRANTED;
        }
        return files ? 1 : 0;
    }

    /** 跟 MusicBox 一样：启动时没有「所有文件访问」就跳一次设置页。 */
    private void ensureStorage() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                if (Environment.isExternalStorageManager()) return;
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } else if (Build.VERSION.SDK_INT >= 23) {
                if (checkSelfPermission("android.permission.WRITE_EXTERNAL_STORAGE")
                        == PackageManager.PERMISSION_GRANTED) return;
                requestPermissions(new String[]{"android.permission.WRITE_EXTERNAL_STORAGE"}, 12);
            }
        } catch (Throwable t) {
            // 个别 ROM 没有这个设置页：不跳也行，界面里还有「更改目录」和启动时的提示
        }
    }

    private void openAllFiles() {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) {
                toast("已经有所有文件访问权限了");
                return;
            }
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Throwable t2) {
                    toast("打不开设置，请手动到 设置 → 应用 → 本应用 → 权限 里开启");
                }
            }
        } else {
            if (checkSelfPermission("android.permission.WRITE_EXTERNAL_STORAGE") == PackageManager.PERMISSION_GRANTED) {
                toast("已经授权了");
                return;
            }
            requestPermissions(new String[]{"android.permission.WRITE_EXTERNAL_STORAGE"}, 12);
        }
    }

    // ------------------------------------------------------------ 公钥

    private void refreshKeys() {
        if (keysBox == null) return;
        keysBox.removeAllViews();
        List<AuthStore.Entry> list = auth.list();
        if (list.isEmpty()) {
            tvKeyHint.setText("还没有公钥。把电脑上的 ~/.ssh/id_ed25519.pub 整行粘进来（点下面「添加公钥」）");
            return;
        }
        tvKeyHint.setText("共 " + list.size() + " 把・存在 " + workDir.getAbsolutePath() + "/authorized_keys");
        for (int i = 0; i < list.size(); i++) {
            final AuthStore.Entry en = list.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(6), 0, dp(6));

            TextView tv = new TextView(this);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tv.setTextColor(C_FG);
            tv.setTypeface(Typeface.MONOSPACE);
            String head;
            if (en.ok()) {
                head = en.type + "  " + (en.comment == null || en.comment.isEmpty() ? "(无备注)" : en.comment);
            } else {
                head = "无效行：" + (en.line.length() > 30 ? en.line.substring(0, 30) + "…" : en.line);
            }
            tv.setText(head + "\n" + en.fp);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(tv, lp);

            TextView del = new TextView(this);
            del.setText("删除");
            del.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            del.setTextColor(C_HOT);
            del.setBackgroundResource(R.drawable.btn);
            del.setGravity(Gravity.CENTER);
            del.setClickable(true);
            del.setFocusable(true);
            del.setPadding(dp(12), dp(6), dp(12), dp(6));
            del.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { confirmDelete(en); }
            });
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp2.leftMargin = dp(8);
            row.addView(del, lp2);

            keysBox.addView(row);
        }
    }

    private void confirmDelete(final AuthStore.Entry en) {
        new AlertDialog.Builder(this)
                .setTitle("删除这把公钥？")
                .setMessage((en.comment == null || en.comment.isEmpty() ? en.fp : en.comment)
                        + "\n删掉后用它登录的客户端会被拒绝。")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        auth.remove(en);
                        refreshKeys();
                        toast("已删除");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showAddKeyDialog() {
        final EditText ed = new EditText(this);
        ed.setHint("ssh-ed25519 AAAA… comment");
        ed.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        ed.setTypeface(Typeface.MONOSPACE);
        ed.setTextColor(C_FG);
        ed.setHintTextColor(C_DIM);
        ed.setBackgroundResource(R.drawable.bg_input);
        ed.setPadding(dp(10), dp(10), dp(10), dp(10));
        ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ed.setMinLines(4);
        ed.setGravity(Gravity.TOP | Gravity.START);

        FrameLayout box = new FrameLayout(this);
        int pad = dp(18);
        box.setPadding(pad, dp(4), pad, 0);
        box.addView(ed, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("添加公钥")
                .setView(box)
                .setPositiveButton("添加", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (!dirReady()) {
                            toast("工作目录写不了，先给「所有文件访问」权限");
                            return;
                        }
                        String err = auth.add(ed.getText().toString());
                        if (err != null) {
                            Updater.showError(MainActivity.this, "没加进去", err);
                        } else {
                            refreshKeys();
                            toast("已添加，立即生效（不用重启服务）");
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ 后台保活（【0.0.6】电池优化白名单）

    private boolean ignoringBattery() {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    /** 刷新「后台保活」卡片：电池优化是否已忽略 + 按钮文案。 */
    private void refreshKeep() {
        if (tvKeep == null || btnKeep == null) return;
        if (ignoringBattery()) {
            tvKeep.setText("● 已忽略电池优化（切后台不会被省电策略冻结）");
            tvKeep.setTextColor(C_OK);
            btnKeep.setText("电池优化设置");
        } else {
            tvKeep.setText("○ 电池优化未忽略：切到后台可能被系统冻结");
            tvKeep.setTextColor(C_GOLD);
            btnKeep.setText("允许忽略电池优化");
        }
    }

    /** 未忽略 → 弹系统对话框请求忽略电池优化；已忽略 → 打开电池优化设置页。 */
    private void keepAction() {
        if (ignoringBattery()) {
            openBatterySettings();
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            openBatterySettings();
        }
    }

    private void openBatterySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Throwable t) {
            toast("打不开电池优化设置，请手动到 设置 → 电池 → 电池优化 里把本应用设为「不允许优化」");
        }
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            toast("打不开应用设置，请手动到 设置 → 应用 → 本应用 里查看");
        }
    }

    // ------------------------------------------------------------ 小工具

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}