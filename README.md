# SSH 服务端（Android 原生）

让手机稳定当 SSH 服务端的独立 app。**不需要 Termux，也不需要 root。**

## 为什么做这个

用 Termux 当 SSH 服务端时，手机息屏一会儿就会断——根因不是 sshd 挂了，而是华为按 **UID 冻结整个
`com.termux` 进程组**（SIGSTOP，进程还在但不执行）。`termux-wake-lock` 只管 CPU 深睡，管不了按 app 冻结；
反向隧道在冻结窗口里一样是死的。

唯一能改冻结结局的办法：**让 sshd 跑在一个自己就是 app 的进程里，由它给自己起前台服务**。
本 app 就是这个壳：包名 `com.biozzz.sshserver`，前台服务类型 `dataSync|mediaPlayback`（0.0.6 起
`specialUse` 改为 Android 12 原生认识的类型；0.0.7 起加 `mediaPlayback` + `MediaSession` + 循环播放
极低幅保活音频，把进程伪装成正在播放的媒体应用，绕开华为的后台冻结），另加一把 `PARTIAL_WAKE_LOCK`
和「忽略电池优化」申请。

## 功能

- SSH 服务端：Apache MINA SSHD 2.12.1（纯 Java，jar 在 `app/libs/` 随仓库提交）
- 认证：**仅公钥**，任意用户名；公钥存在工作目录的 `authorized_keys`，界面里可增删，改完立即生效
- Shell / exec：`/system/bin/sh`；SFTP：根目录 = 工作目录（可以用 `sftp` / `scp` 传文件）
- **工作目录（连接一个目录，不藏私有目录）**：默认 `/storage/emulated/0/我的工具/ssh`，界面里可改。
  shell 的初始目录、SFTP 的根、`authorized_keys`、主机密钥、日志、心跳、崩溃记录全在这一个目录里
- 主机密钥：RSA 3072，工作目录下 `hostkey_rsa.ser`，首次启动生成；界面显示 SHA256 指纹
- 端口可改（默认 **8022**，沿用 Termux sshd 的端口，电脑上的脚本不用改）
- 前台服务通知：显示状态 + 「停止」按钮；开机自启（华为可能拦，不影响手动启动）
- 保活心跳：每 15 秒往工作目录的 `heartbeat.log` 写一行，用来验证后台到底扛没扛住冻结
- 检查更新：读 Gitee 仓库最新发行版的 `SshServer-*.apk`（匿名）
- 深色界面（配色对齐 MusicBox）；日志环形缓冲 + 工作目录 `app.log`（错误带完整堆栈）；崩溃写 `crash.log`
- 0.0.1 起安卓上 MINA SSHD 的 `ServerBuilder` 初始化失败（`NoClassDefFoundError: org.apache.sshd.server.ServerBuilder @ SshServer.java:441`）已修复：
  Android 缺少 `user.name` 和 `user.home` 两个系统属性，启动前在 `SshEngine` 里自动补上（0.0.2 补了前者，0.0.3 补全后者）
- 0.0.3：界面删除了「系统保活」卡片；启动失败提示可点击复制并带异常链；运行日志可正常滑动、长按整段复制；APK 内 dex 改为压缩存储（约 2.0MB → 约 1.0MB）
- 0.0.4：修复 Android 缺少 `javax.management` 导致 MINA `ExceptionUtils` 解包异常时抛 `NoClassDefFoundError`（补 `ReflectionException` / `MBeanException` 兼容桩）；启动失败只在出现新错误时自动滚到错误提示一次，之后可正常滑动到「检查更新」
- 0.0.5：端口被本应用旧进程（如更新后华为没杀掉的旧实例）占用时自动沿用旧进程的 sshd，不再报 `BindException`；右上角新增参考 MusicBox 的电源退出按钮，确认后停服务、结束所有本应用进程并退出
- 0.0.6：前台服务类型 `specialUse` → `dataSync`（Android 12 原生认识；`specialUse` 是 API 34 才有的，华为 4.x 不认，等于普通 FGS）；新增 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 权限，界面加「后台保活」卡片：显示当前是否已忽略电池优化、一键弹系统对话框请求忽略、「打开本应用设置」入口
- 0.0.7：前台服务类型加 `mediaPlayback`（与 `dataSync` 位或一起传），服务内建 `MediaSession` 并用 `MediaPlayer` 循环播放 1 秒极低幅白噪 WAV（USAGE_MEDIA，听不见但不全 0，不抢音频焦点），通知挂 MediaStyle；目的是让华为把进程当成播放中的媒体应用而不冻结

## 结构

```
app/
  AndroidManifest.xml        包名 com.biozzz.sshserver，前台服务类型 dataSync|mediaPlayback
  build.sh                   手工构建：aapt2 -> javac -> d8 -> 打包 -> zipalign -> apksigner
  libs/                      MINA SSHD 2.12.1 (core/common/sftp) + slf4j-api + eddsa
  res/                       深色界面布局、按钮/卡片/输入框背景、通知图标、启动图标
  src/com/biozzz/sshserver/
    SshEngine.java           MINA SSHD 装配（纯 Java，可在电脑 JVM 上直接自测）
    ShellCommand.java        一条会话对应一个 /system/bin/sh 进程
    AuthStore.java           authorized_keys 读写 / 校验
    AppLog.java              环形日志 + app.log + heartbeat.log（纯 Java）
    SshService.java          前台服务 + wakelock + 保活音频（MediaSession/MediaPlayer）+ 心跳 + 通知
    MainActivity.java        原生 View 单页界面（深色）
    Updater.java / InstallResult.java / CrashHandler.java / BootReceiver.java
  src/org/slf4j/impl/StaticLoggerBinder.java   MINA 日志接入 AppLog
工具/
  发发行版.py                把 SshServer.apk 挂到 Gitee 发行版（tag apk-v<版本>）
```

## 构建

需要 Android SDK：`build-tools 35.0.0` + `platform android-34`，JDK 8+（脚本用 `--release 8`）。
先设环境变量 `ANDROID_HOME` 指向 SDK，然后在 Git Bash 里：

```sh
cd app && sh build.sh        # 产出 app/SshServer.apk
```

## 装到手机

1. 把 `app/SshServer.apk` 拷到手机安装（允许一次「安装未知来源」）。
2. 打开 app，按提示给「所有文件访问」权限（默认工作目录在共享存储里，没它写不了；不想给就改目录）。
3. 「已授权公钥」→ 添加公钥：把电脑 `~/.ssh/id_ed25519.pub` **整行**粘进去。
4. 点「启动服务」。通知栏出现「SSH 服务运行中」。
5. 电脑端照旧连：`ssh -p 8022 任意用户名@<手机 IP>`。**主机指纹变了**，第一次连要删掉 `known_hosts` 里手机的旧行。
6. 华为 / 荣耀必做（否则前台服务也可能被冻）：
   - 设置 → 应用 → 应用启动管理 → 本应用 → 改为「手动管理」，三个开关全开；
   - 设置 → 电池 → 电池优化 → 本应用设为「不允许优化」；
   - 最近任务里给本应用加锁。

## 怎么判断「真的稳了」

看界面里的「保活心跳 N 次 · X 秒前写入」，或者过一夜后读工作目录下的 `heartbeat.log`：

```sh
tail -5 /storage/emulated/0/我的工具/ssh/heartbeat.log
```

每 15 秒一行；如果中间有几分钟到几小时的断档，就是又被冻了。

## 已知边界

- 没有 PTY：`top`、`vim` 这类要终端的程序用不了，普通命令和管道没问题
- 没做端口转发（`RejectAllForwardingFilter`）；没做密码认证
- 工作目录里放着主机私钥和 `authorized_keys`，别把这个目录公开分享出去

## 开发约定

向 MusicBox 借鉴的做法已固化为安卓 app 固定要求，见
[`docs/安卓App固定要求-向MusicBox借鉴.md`](docs/安卓App固定要求-向MusicBox借鉴.md)。

## 发版

```sh
python 工具/发发行版.py --token-file <令牌文件>
```

令牌只通过 `?access_token=` 传，不打印、不入库。