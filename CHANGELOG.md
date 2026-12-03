# 变更日志

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 与 [语义化版本](https://semver.org/lang/zh-CN/)。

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
