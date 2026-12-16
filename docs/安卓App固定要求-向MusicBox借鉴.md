# 安卓 App 固定要求（向 MusicBox 借鉴的清单）

这份文档记录 SSH 服务端项目（0.0.1 / 0.0.2）从 MusicBox 借鉴了哪些做法。
以后做任何 Android 原生 app，下面这些是**固定要求**，不用每次重新商量。

## 1. 仓库与版本号

- 版本号从 **0.0.1** 起，修 bug / 小功能递增最后一位：0.0.1 → 0.0.2 → 0.0.3……
- `AndroidManifest.xml` 里 `versionCode` 必须同步递增（自动更新靠它判断新旧）。
- 仓库保持干净的提交历史；公开仓库只放项目本身，不放任何本机信息。
- 发行版 tag 统一用 `apk-v<versionName>`（例如 `apk-v0.0.2`），附件与 tag 对应。

## 2. 构建：不依赖 Gradle，手工脚本

- 用 `app/build.sh` 一条命令走完：
  `aapt2 编译资源 → aapt2 link 生成 R.java → javac --release 8 → d8 转 dex → 打进 APK → zipalign → apksigner`。
- SDK 路径不写死：必须从环境变量 `ANDROID_HOME` 读取（缺了就报错提示），仓库里不能出现本机路径。
- 依赖 jar 直接放 `app/libs/` 随仓库提交（本测试环境取 Maven Central 不方便）。
- `debug.keystore` 随仓库保存并一直沿用：签名一变，老版本就无法覆盖安装、自动更新也会失败。
- 打包时把 `classes*.dex` 全部并入 APK（类多了 d8 会拆多 dex），且必须用 ZIP_DEFLATED 压缩存储
  （Python `zipfile.write` 默认 stored 会把 2MB 的 dex 原样塞进去；压缩后约 850KB）。

## 3. 界面：深色、原生 View、一屏信息

- 原生 View，不套 WebView；单页 `ScrollView`。
- 深色色板固定对齐 MusicBox：
  - 背景 `#16181D`、卡片 `#1D2026`、卡片描边 `#2A2E36`
  - 正文 `#E6E8EE`、次要文字 `#8B93A1`
  - 强调 `#4F9CF9`、成功 `#3FB950`、警告 `#F0B429`、危险 `#E5484D`
- 卡片式分组，每组一个标题 + 说明文字；按钮用可点击 `TextView` + `selector drawable`（`btn` / `btn_primary`），主题用 `Theme.Material.NoActionBar`，状态栏/导航栏染成背景色。
- 运行日志直接放在界面里（等宽字体、可滚动、自动跟到底部），出问题用户能截图。
- 界面只保留真正有用的卡片；别堆「系统保活」这类说教式设置卡片（已在 0.0.2 按要求删掉）。
- 启动失败自动滚到错误提示只能是**一次性**的（出现新错误文本时滚一次）；不能每秒重复 `setText`/抢焦点，否则外层 `ScrollView` 会反复滚回错误处，用户滑不到底部的「检查更新」。错误文本不变时不要重绘；滚动用显式 `smoothScrollTo`，不要靠焦点。
- 右上角必须有参考 MusicBox 的**电源图标退出按钮**（深色小方块 `btn` 背景 + 灰色电源图标）：点击先弹确认框，确认后停服务、`finishAndRemoveTask()`、延迟约 300ms `Process.killProcess(myPid())`。只 `finish()` 不够——华为可能不杀进程、残留旧代码/旧 sshd。退出时还要清掉同包名残留进程。
- 启动 sshd 遇到 `BindException: Address already in use` 时，先确认占用端口的是不是本应用旧进程（`/proc` 扫同包名进程 / `sshd.pid`，并探测端口有 `SSH-2.0-` 横幅），是就沿用旧进程并在界面显示运行中，停止/退出时再把旧进程杀掉，不要直接报错。

## 4. 数据目录：连接一个工作目录，不藏私有目录

- **不把数据/日志/配置塞进 app 私有目录**。
- 像 MusicBox 一样让用户「连接」一个工作目录：默认放 `/storage/emulated/0/我的工具/<子目录>`，界面上可查看、可修改（持久化到 SharedPreferences）。
- `authorized_keys`、主机密钥、日志、心跳、崩溃记录、shell 初始目录、SFTP 根目录全部放在这个工作目录里。
- 启动时若没有「所有文件访问」权限（`MANAGE_EXTERNAL_STORAGE`，Android 8–10 用 `WRITE_EXTERNAL_STORAGE`），像 MusicBox 一样自动跳一次系统授权页；没有权限时界面上用黄色警告提示怎么处理。
- 项目自身设置（端口、目录、开关）放 SharedPreferences，可编辑、可持久化。

## 5. 日志与崩溃

- 自建 `AppLog`：内存环形缓冲（界面展示）+ 落盘 `app.log`（超过 256KB 轮转 `.1`），纯 Java 实现，方便电脑 JVM 自测。
- 错误日志必须打**完整异常链和堆栈**（只打一行 `toString` 会把真正原因藏掉，0.0.2 的 `NoClassDefFoundError` 排查就是教训）。
- `CrashHandler` 捕获未处理异常，写 `crash.log` 到工作目录并记入 `AppLog`，然后交回系统默认处理器。
- 关键后台逻辑（如前台服务）写心跳到工作目录（`heartbeat.log`，定时一行），用来验证有没有被系统冻结。

## 6. 自动更新与发版

- 更新检查读 Gitee Releases API：`https://gitee.com/api/v5/repos/<owner>/<repo>/releases/latest`，直接访问 Gitee，不走代理。
- 请求必须带 User-Agent（Gitee API 要求）；只认符合 `AppName-*.apk` 命名的附件。
- 启动后延迟静默检查一次，界面底部有「检查更新」按钮可手动检查。
- 安装走 `PackageInstaller`，`PendingIntent` 用 `FLAG_MUTABLE`，静态注册 `InstallResult` 接收回执（`com.<pkg>.INSTALL_RESULT`），Manifest 声明 `REQUEST_INSTALL_PACKAGES`。
- 版本比较按 `0.0.x` 数字逐段比较，不能按字符串比。
- 发版脚本放 `工具/发发行版.py`：令牌优先从命令行 `--token-file` 读，其次本地令牌文件/环境变量；令牌只用 `?access_token=` 查询参数传递，不打印、不写入仓库；同名旧附件先删再传。

## 7. 公开仓库隐私红线

推送前必须逐项检查，公开仓库里**绝对不能出现**：

- 本机绝对路径（如 `C:/Users/...`、`E:\...`、桌面/下载目录名）
- 令牌文件路径或令牌内容
- 内网 IP、Tailscale IP、MagicDNS 域名
- 个人账号相关的私密资料（公开账号名/仓库名除外）

`build.sh` 等脚本不写死个人 SDK 路径；注释和 README 同样要清理。一旦泄露：删仓库重建、清 git 历史，再重新推送。

## 8. 代码与注释约定

- 注释写清「为什么这么做、踩过什么坑」，不只是复述代码。
- 不依赖 Termux / root；纯 Java 引擎逻辑与 `android.*` 解耦，能在电脑 JVM 上先跑通再上手机。
- 引擎和 UI 分开：`SshEngine` 这类纯 Java 类可在 JVM 上做回归测试。
- 第三方库的 Android 兼容坑要写进源码注释（例如 MINA SSHD 依赖 `user.name` 和 `user.home` 两个系统属性，Android 都没有；必须在触碰 MINA 类之前补上，否则 `ServerBuilder` 初始化失败并表现为 `NoClassDefFoundError`）。
- Android 也没有 `javax.management`；MINA SSHD 的 `ExceptionUtils.peelException` 会引用 `ReflectionException` / `MBeanException`，缺类会在异常解包时抛 `NoClassDefFoundError` 盖住真正的启动错误（0.0.4 踩到）。已在 `src/javax/management/` 提供最小兼容桩，升级 MINA 后要重新确认是否还需要。
- Android 测试用官方 SDK 模拟器（AVD + `adb`、`-no-window`）最省事；本机没有虚拟化时先装 AEHD 驱动，`-accel off` 软件仿真会直接崩。

## 9. 新项目开工检查表

1. 仓库是否公开？先确认隐私红线（第 7 节）再提交。
2. 版本号是否从 `0.0.1` 起、`versionCode` 是否递增？
3. 是否有 `build.sh`（不写死 SDK 路径）和固定的 `debug.keystore`？
4. 界面是否用深色色板、卡片式、日志可见？
5. 数据是否放在用户可选的「工作目录」，是否自动引导「所有文件访问」？
6. 是否有 `AppLog` + `CrashHandler` + 完整堆栈日志？
7. 是否接了 Gitee Releases 自动更新 + `发发行版.py`？
8. README 是否说明用法、构建方式、发版方式，且不含个人路径？