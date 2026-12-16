# 变更日志

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 与 [语义化版本](https://semver.org/lang/zh-CN/)。

## [2.0.1] - 2026-12-16

相较于 2.0.0（提交 `9d95159`），本版重点改进 i.MX6 车机的桌面启动、音乐控制和 CarPlay 画面恢复。`versionCode = 20000001`。升级时请沿用原来的发行组合，并确认签名和共享 UID 兼容。

### 桌面与媒体

- **桌面启动**　状态区和侧栏一起加载，应用列表在后台预读。首页卡片完成首次绘制后再启用玻璃效果，并重新检查启动期间修改的图标顺序和隐藏设置。
- **壁纸与翻页**　壁纸缓存改为流式读写，减少整屏位图复制。拖动页面或停留在应用网格时，媒体卡片暂停刷新进度，回到首页后恢复。
- **音乐控制**　桌面与下拉面板同步播放器、曲目和播放进度。切换酷我、QQ 音乐等播放器时，修复封面串台、暂停后进度继续走以及播放按钮短暂跳回的问题。

### CarPlay

- **连接与画面恢复**　切换连接方式时释放旧会话占用的解码器。限制因视频尺寸不匹配而反复重建解码器的次数，减少黑屏，静止画面保留最后一帧。
- **语音接入**　新增供车机语音服务调用的打开和连接入口。已连接时可返回投屏画面，未连接时只有连接指令会发起新会话。需要车机语音服务具备相应权限。

### 可选模块

- **系统界面**　修正空调面板重复弹出和风量操作后过早收起的问题。亮度和音量共用车机回调。最近任务支持重新打开进程已退出的应用，横向滑动结束后再对齐卡片。
- **电视直播**　更换直播源后不再沿用旧频道缓存，暂停播放后丢弃迟到的加载结果。跨站跳转时不再转发原站的私密请求头。

### 维护与兼容性

- **设置与恢复**　在线壁纸列表或缩略图加载失败后可重试。清理缓存时跳过指向目录外的链接，恢复原厂应用前检查备份完整性和安装包身份。
- **Android 4.4 兼容性**　固定目标 SDK 为 19，新增 DEX 接口检查脚本 `tools/check_api19.py`。修正文档中各发行包的共享 UID 说明。

## [2.0.0] - 2026-12-11

`versionCode` 为 `20000000`，同时高于原厂 `S311WT_SystemUI` 的 `10001140`（`1.0.1.14.release`）与原厂桌面 `WT_Launcher` 的 `10817230`（`1.8.17.23.release`）。同包名安装时可直接覆盖 `/system/app` 里的原厂系统应用。四个发行包都会在开机后登记为默认主页。

### 新增

- **手势**：左缘内滑返回，底部上滑回桌面，底部按住打开最近任务。底部和顶部各有一条居中的短提示。手势挂在桌面进程里，不带 SystemUI 的包也能用。桌面在前台时顶部提示不接收触摸。
- **在线更新与出厂回滚**：桌面设置支持 HTTPS 流式下载更新包，并在静默安装前校验包名、同证书签名与 SHA-256（安装结果经 `IPackageInstallObserver` 实测回传）。内置原厂 `SystemUI` / `WT_Launcher` 私有备份与一键恢复出厂版本流程。
- **导航卡多源支持**：支持在桌面设置中选择高德或腾讯地图车机版（跨屏实时画面与小部件自动择优回落）。
- **第三方音乐卡片联动**：新增通知桥接（`MediaNoticeHub`），支持在 Android 4.4 车机上显示与控制第三方车机播放器。
- **空调与大灯 HUD 桥接**：新增 CAN 大灯高度桥接（`CanLightHeightBridge`）与空调弹出策略（`AcHudPolicy` / `AcHudTrigger`），减少无关弹窗。

### 优化

- **桌面导航卡低延迟**：高德 9.1 公众版跨屏探测失败后按版本号持久化，回桌面与重启后不再反复探测 `AutoSimilarWidgetService` / 挂底层 `TextureView`；取消高德无谓的 `updateAppWidgetOptions` 与回桌面强刷 `APPWIDGET_UPDATE`；首屏导航卡启动延迟由 4.5 秒缩短至 150 毫秒。
- **i.MX6 / Android 4.4 性能与内存**：桌面切入后台（如全屏导航、CarPlay）时暂停媒体卡片定时器及各数据源高频轮询；`CarDeckBgPool` 核心线程提升至 4 消除阻塞饥饿；`CarDeckTheme` 与状态栏读取接入缓存；修复 `AppCell` 毛玻璃采样坐标；`RecentsActivity` 缩略图不再反向放大（峰值内存降为约四分之一）；HUD 滑条与进度条消除高频 Shader 重建；CarPlay USB OUT 传输改 `JNI_ABORT` 消除每包 16 KB 回拷，`lwIP` 线程改按 `sys_timeouts_sleeptime()` 动态唤醒；修复 `DiagnosticDownloadServer` 读头 O(N²) 内存抖动。
- **桌面布局与 CarPlay 交互**：不替换系统界面时，左侧轨道收起，卡片从左侧 144 像素之后开始排，给原厂竖向导航留出空位，宽度按实机屏幕计算。CarPlay 连接后，下一曲和上一曲在后台也由 CarPlay 接管（车机本地音乐播放时不接管）；切源、音量、静音和语音仍留给车机；有线通话时音量条标题显示「通话」；支持有线接入时释放原厂 USB 占用（`UsbOwnerRelease`）。

### 修复

- **壁纸日间死循环与竞态**：修复 `WallpaperView` 日间模式使用自定义壁纸时每帧反复重建 1920×720 Bitmap 并写盘的死循环，消除后台合成线程并发修改 UI `Paint` 与 `Bitmap.recycle()` 竞态。
- **Android 4.4 (API 19) 崩溃与泄漏**：修复 `UsbPermissionActivity` / `UsbConfirmActivity` 调用 API 21 `getProductName()` 必崩与 API 19 授权/UMS 签名不匹配；修复旧版通知 `Notification.extras == null` NPE、`RingtonePlayerService` Parcel 错位、`AcHudTrigger` `NaN != NaN` 误弹空调、`TvActivity` 异常路径泄漏硬件 VPU 解码器、`SyncUsbfsNcmIo` 返回 0 字节死循环、`AndroidMediaSink` 关闭后晚到音频包泄漏；修复多处 Binder `DeathRecipient`、`HomeActivity` Context、`AirConditionPanel` 旧布局与 `NavSource`/`TireSignalSource` 停止清理遗漏；`CarDeckIo.writeAtomic()` 改唯一临时文件 + `fsync` + 原子重命名。
- **系统权限与通信安全加固**：收敛 `SystemUIService`（`exported="false"`）、`TakeScreenshotService`、`UsbStorageActivity`、`DessertCaseDream`、`RecentsPreloadReceiver` 及 `BootReceiver` 的导出与权限校验；OTA 与出厂备份目录迁出公共 `/sdcard` 并增加包名/签名/哈希校验；CarPlay `AirPlaySession` 未完成 `pair-verify` 前严格拦截控制指令与 `/auth-setup`，`ScreenStream` 拒绝未认证短帧，补充 `StreamBuffer`/`UsbMuxFrameBuffer`/并发连接上限及加密与 bplist 边界校验；修复 `lwip_ncm_direct.c` 销毁与活跃读线程 UAF 并以 `poll()` 替换 `FD_SET` 消除栈越界，修复 `chacha_jni.c` 整数溢出与空指针校验；`TvStreamProxy` 增加 128-bit 随机路径 Token、防回环 SSRF、M3U8 2 MB 上限与响应头换行过滤；`DiagnosticDownloadServer` 绑定具体局域网 IP 并升级 128-bit 常量时间 Token。

## [0.1.0] - 2026-12-03

CarDeck 初始化版本（`versionCode = 1`）。此版本即项目基线，适配长安 CS75 Plus 2020 款车机，不保证兼容其它系统。基础是桌面、桌面设置和 CarPlay；SystemUI 与电视直播按需编入。

### 新增

- **桌面**：横向全屏主桌面，含车辆状态、胎压、空调、媒体、导航、天气、手机互联组件页，自适应应用网格（4/5/6 × 2/3/4），侧边快捷轨道与动态壁纸。
- **桌面设置**：主题与环境光、本地和在线壁纸、桌面布局预览、应用图标、CarPlay 连接设置、带 Tab 补全的调试终端，以及隐私脱敏诊断报告（健康检查、软硬件与权限、OEM 与车机信息、模块状态、CarPlay 诊断、`boot.log` / `diag.log` / `logcat`）。报告支持 U 盘导出、应用内预览和扫码下载。
- **CarPlay**：独立 `:carplay` 进程，支持 USB 有线与无线连接，集成 `libopus` 与 `lwIP`，并转发仪表导航、适配方向盘按键、联动日夜间外观。进入画面后直接显示视频，不展示加载动画和阶段提示；连接失败时提供重试与返回桌面。设备名与默认热点名称为 CarDeck。
- **SystemUI（可选）**：`SystemUIService`、下拉控制中心、通知、空调面板、音量 / 亮度 / 大灯高度 HUD、手势导航与最近任务。
- **电视直播（可选）**：独立 `:tv` 进程，解析 M3U/TXT，分类频道，同频道多线路容灾，收藏，以及本地 HLS/HTTPS 流代理。
- **模块化发行**：基础（桌面 + 桌面设置 + CarPlay）之上用 `-Pmodules` 组合 `systemui` 与 `tv`，得到 4 个发行包。支持 `BuildConfig` 开关、清单片段合并、按模块隔离资源，以及 `-PappId`、`-PsharedUserId`、`-Ppersistent`、`-PversionName`、`-PversionCode`。不替换 SystemUI 时包名为 `com.cardeck.launcher`，接管 SystemUI 时包名为 `com.android.systemui`。
- **构建与发布**：[`tools/build_packages.ps1`](tools/build_packages.ps1) 一次构建全部发行包；[`.github/workflows/release.yml`](.github/workflows/release.yml) 并行测试、构建、校验并发布。
- **Android 4.4 网络**：内置 Conscrypt TLS 1.2 与现代 CA 根证书，使车机可以访问当前的 HTTPS 服务。证书文件纳入版本库：`common/assets/cacerts/ca-bundle.pem`、`launcher/res/raw/cardeck_ca_bundle.pem`、`carplay/common/src/main/res/raw/update_ca_bundle.pem`。
