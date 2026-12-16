# CarDeck

CarDeck 适配长安 CS75 Plus 2020 款车机（Android 4.4，API 19）。所有版本均包含桌面、桌面设置和 CarPlay，可选配 SystemUI 与电视直播。其他车型及系统尚未验证。

当前版本 **v2.0.1**（`versionCode = 20000001`）。[选择发行包](#发行组合) · [安装与升级](#安装与升级) · [完整变更记录](CHANGELOG.md)

## 从 2.0.0 升级

- **桌面** 优先显示状态区、侧栏和首页卡片，后台预读应用列表。翻页时减少不可见卡片的刷新，壁纸缓存按流读写。
- **音乐** 桌面和下拉面板同步播放状态，修复切换播放器后封面、进度和控制对象不一致的问题。
- **CarPlay** 改进连接切换和解码恢复，增加供车机语音服务调用的打开与连接入口。
- **可选模块** SystemUI 改进空调弹窗与最近任务，电视直播修复切换源后仍显示旧频道的问题。

---

## 模块

### 基础

每个发行包都包含这三项：桌面、桌面设置、CarPlay。

- **桌面（`launcher`）**：横向全屏主桌面。组件页包括车辆信息、胎压、空调、媒体（含第三方车机播放器通知联动）、导航（支持高德与腾讯车机版跨屏/小部件自动切换）、天气和手机互联；应用网格按 4/5/6 列与 2/3/4 行自适应；另有侧边快捷轨道、动态壁纸、系统状态图标和边缘手势。手势在每个发行包里都有。
- **桌面设置（`softsettings`）**：主题与环境光、本地 / 在线壁纸、桌面布局预览、自定义图标、CarPlay 连接设置、原厂备份与一键回滚、HTTPS 校验在线更新，以及带 Tab 补全的调试终端。可一键生成隐私脱敏诊断报告，内容覆盖健康自检、进程、服务、权限、OEM 车机状态、各模块运行信息、CarPlay 诊断，以及 `boot.log`、`diag.log` 和 `logcat`。报告可导出到 U 盘、在应用内预览，或通过局域网扫码下载。
- **CarPlay（`carplay`）**：独立 `:carplay` 进程，支持有线 USB 与无线连接。包含 `libopus` 音频、`lwIP` 用户态网络中继、仪表导航转发、方向盘按键和日夜间模式联动。进入画面后直接显示视频，不展示加载动画和阶段提示；连接失败时提供重试和返回桌面。对外设备名、默认热点名称为 CarDeck。

### 可选模块

| 模块 | 进程 | 能力 |
| --- | --- | --- |
| `systemui` | 主进程中的 `SystemUIService` | 下拉控制中心、通知、离开桌面后的状态栏、空调面板、亮度 / 音量 / 大灯高度 HUD、最近任务 |
| `tv` | `:tv` | M3U / TXT 直播源、频道分类、同频道多线路容灾、收藏，以及面向 Android 4.4 的本地 HLS/HTTPS 流代理 |

---

## 发行组合

| 版本标签 | `-Pmodules` | 包含内容 | Release 包名 | `sharedUserId` | `persistent` | 场景 |
| --- | --- | --- | --- | --- | --- | --- |
| `desktop` | `desktop` | 桌面 + 桌面设置 + CarPlay | `com.cardeck.launcher` | 未声明 | `false` | 只替换桌面，保留原厂 SystemUI |
| `desktop-tv` | `desktop,tv` | 基础 + 电视直播 | `com.cardeck.launcher` | 未声明 | `false` | 独立桌面，带 IPTV |
| `desktop-systemui` | `desktop,systemui` | 基础 + SystemUI | `com.android.systemui` | `android.uid.systemui` | `true` | 替换 SystemUI |
| `full` | `all`（默认） | 全部模块 | `com.android.systemui` | `android.uid.systemui` | `true` | 完整版本 |

参数别名：`base` 等于 `desktop`，`full` 等于 `all`。Debug 包名追加 `.avd`，默认 `sharedUserId` 为 `android.uid.systemui.avd`。界面上的应用名是 CarDeck。`-Pmodules` 只接受 `all`、`full`、`desktop`、`base`、`systemui`、`tv`。

---

## 安装与升级

已有 CarDeck 的用户请优先选择相同发行组合，核对包名、签名和共享 UID。仅凭版本号更高无法判断能否覆盖安装。全功能版对应 `CarDeck-v2.0.1-full-release.apk`。

1. 停车并断开 CarPlay。从 GitHub Release 下载对应 APK，用 `SHA256SUMS.txt` 核对。
2. 安装前先用 ES 文件浏览器把 `/system/app` 里的原厂文件备份出来，尤其是 `systemui.apk`。出现问题时把备份复制回去即可回滚。
3. 首次安装 `desktop` 或 `desktop-tv` 时可独立安装，保留原厂系统界面。
4. 首次部署 `desktop-systemui` 或 `full` 时，需要按车机系统应用的部署方式替换 `/system/app/systemui.apk`，然后重启。已有同签名版本的用户可在桌面设置中检查更新。

## 使用

- **桌面**：按主页键进入。左右切换车辆、胎压、空调、媒体、导航、天气和手机互联，应用网格按屏幕自适应，侧边轨道放常用应用。不替换系统界面时，内容从左侧 144 像素开始，避开原厂导航。
- **手势**：左缘内滑返回，底部上滑回桌面，底部按住打开最近任务。底部和顶部各有一条短提示。不替换系统界面时，手势条从原厂导航右侧开始。桌面在前台时，顶部提示不挡住下拉和右上角时钟。
- **桌面设置**：在应用列表中打开「桌面设置」。可切换经典、运动、简约和日间、夜间、自动，更换本地或在线壁纸，预览布局，替换应用图标，并管理 CarPlay 连接。
- **CarPlay**：从桌面的手机互联卡片进入。设备名和默认热点名是 CarDeck，支持 USB 有线与无线。进入后直接显示手机画面；失败时可重试或返回桌面。连接前先关闭其他投屏。有线连接时系统可能弹出 USB 授权。连接后，下一曲和上一曲在后台也交给 CarPlay；切源、音量、静音和语音仍由车机处理。车机正在播本地音乐时，上下一曲也不接管。有线通话时音量条标题为「通话」，调节的仍是媒体音量。
- **诊断**：在桌面设置中生成已脱敏的诊断报告，可导出到 U 盘、在应用内预览，或用手机扫码下载。
- **系统界面**：安装带 SystemUI 的包后，下拉可打开控制中心、通知、空调，以及音量、亮度和大灯高度。
- **电视直播**：安装带直播的包后，从应用列表进入，添加 M3U 或 TXT 源。同一频道可切换线路。
- **更新与回滚**：桌面设置里可以打开「有更新时提示」。打开后回到桌面每天最多提示一次；更新包通过 HTTPS 流式下载到应用私有目录，经包名、同证书签名与 SHA-256 校验后安装并覆盖当前包，不直接改 `/system/app` 里的原厂文件。设置「关于」页支持将原厂备份一键恢复。关闭提示后只能在设置里手动检查。

---

## 工程结构

```text
CarDeck/
├── app/                # 装配壳：Gradle 模块组合、Manifest 片段、单元测试
│   └── src/manifests/  # base / systemui / tv
├── common/             # Application、ConfigProvider、看门狗、TLS 1.2、视觉基础
├── launcher/           # 车载桌面与小组件
├── softsettings/       # 桌面设置与调试终端
├── carplay/            # CarPlay（:carplay-common 与 :carplay-shared JNI）
├── systemui/           # 可选：SystemUI、控制中心、通知、空调与 HUD
├── tv/                 # 可选：独立进程 IPTV
├── tools/              # 批量打包与 API 19 兼容性检查
├── scripts/            # 项目主页生成（build_site.py）
├── site/               # GitHub Pages 主页
└── .github/workflows/  # 测试、4 个发行包与主页发布
```

---

## 构建

| 依赖 | 要求 | 说明 |
| --- | --- | --- |
| JDK | 17+，推荐 21 | Gradle 9.5 需要 JVM 17+；源码目标为 Java 8 |
| Android SDK | `compileSdk = 37`，`minSdk = 19`，`targetSdk = 19` | `local.properties` 的 `sdk.dir`，或环境变量 `ANDROID_HOME` |
| Android NDK | `25.2.9519653`（r25c） | 用于 Android 4.4 的原生库 |
| Python | 3.8+ | 首次构建 `:carplay-shared` 时拉取固定版本的 `libopus` 与 `lwip` |

Android 4.4 使用的 TLS 根证书随仓库提交：`common/assets/cacerts/ca-bundle.pem`、`common/assets/cacerts/ca-bundle.manifest.json`、`launcher/res/raw/cardeck_ca_bundle.pem`。

签名密钥和离线 MFi 凭证不进入 Git。

- Release 签名放在 `signing/platform.jks`（默认密码 `android`，别名 `platform`）。也可以用 `-PkeystorePath`、`-PkeystorePassword`、`-PkeyAlias`、`-PkeyPassword`，或环境变量 `CarDeck_KEYSTORE`、`CarDeck_KEYSTORE_PASSWORD`、`CarDeck_KEY_ALIAS`、`CarDeck_KEY_PASSWORD`。没有密钥时，Debug 包可以正常构建，Release 包不签名。
- 离线 MFi 需要自行准备 `carplay/common/src/main/assets/offline-mfi/identity.pk8` 与 `certificate.p7b`。这两个文件已在 `.gitignore` 中。

### 单组合

```powershell
# 全功能版（默认 -Pmodules=all）
.\gradlew.bat :app:assembleRelease

# 基础：桌面 + 桌面设置 + CarPlay
.\gradlew.bat :app:assembleRelease -Pmodules=desktop

# 基础 + 电视直播
.\gradlew.bat :app:assembleRelease -Pmodules=desktop,tv

# 基础 + SystemUI
.\gradlew.bat :app:assembleRelease -Pmodules=desktop,systemui
```

| 参数 | 示例 | 作用 |
| --- | --- | --- |
| `-Pmodules` | `-Pmodules=desktop,tv` | 选择模块组合 |
| `-PappId` | `-PappId=com.example.cardeck` | 覆盖 `applicationId` |
| `-PoemHome` | `-Pmodules=desktop -PoemHome=true` | 使用原厂桌面包名 `com.android.launcherWT`，Release 使用 `android.uid.system`，不能同时启用 SystemUI |
| `-PsharedUserId` | `-PsharedUserId=` | 空值可移除 Debug 的共享 UID。Release 对 `com.android.systemui` 和 `com.android.launcherWT` 校验指定的 UID，传空值会使构建失败 |
| `-Ppersistent` | `-Ppersistent=false` | 覆盖 `android:persistent` |
| `-PversionName` | `-PversionName=2.0.1` | 覆盖 `versionName` |
| `-PversionCode` | `-PversionCode=20000001` | 覆盖 `versionCode` |
| `-PavdX86` | `-PavdX86` | Debug 包额外打入 `x86` 原生库 |

### 一次打出 4 个包

```powershell
powershell -ExecutionPolicy Bypass -File tools/build_packages.ps1

powershell -ExecutionPolicy Bypass -File tools/build_packages.ps1 `
  -BuildType debug `
  -Combinations desktop, "desktop,tv", all
```

单组合构建产物位于 `app/build/outputs/apk/release/`。批量脚本默认将 4 个 Release APK 写入 `build/packages/`。发布前请核对签名，文件名带 `-unsigned` 的包尚未签名。

---

## 测试与发布

构建 Debug 包后，可在项目根目录执行 `py tools/check_api19.py --show-dependencies`，需要 Python 包 `androguard==4.1.4` 和 Android SDK 37 的 API 数据库。脚本检查 DEX 中的类型、字段和方法引用，发现 `com.android.systemui` 下的代码直接引用 API 20 及以上的公开接口时返回非零退出码。其他包的引用单独统计。反射、JNI 和车机硬件解码仍需另外验证。

```powershell
.\gradlew.bat :carplay-common:testDebugUnitTest :carplay-shared:test :app:testDebugUnitTest

.\gradlew.bat :app:testDebugUnitTest -Pmodules=desktop
.\gradlew.bat :app:testDebugUnitTest -Pmodules=desktop,tv
```

### 发布前检查

1. 同步 `app/build.gradle.kts` 和 `app/src/manifests/base/AndroidManifest.xml` 的版本名与递增的版本号。
2. 在 [变更日志](CHANGELOG.md) 顶部增加与版本名一致的二级标题，例如 `## [2.0.1] - 2026-12-16`。发布流程会提取这一节，主页会展示其中的列表项。
3. 更新 [主页配置](site/config.json) 的 `version` 与 `tag`，运行 `py scripts/build_site.py` 生成 [主页](site/index.html)，核对四个下载文件名。下载链接需要对应的 GitHub Release 发布后才可用。

### 自动化流程

- [主页](.github/workflows/pages.yml) 在主页文件、生成脚本或变更日志推送到 `main` / `master` 后重新生成并部署 GitHub Pages。
- [构建检查](.github/workflows/android.yml) 在推送到 `main` / `master` 以及 Pull Request 上运行单元测试并编译 Debug 包。
- [版本发布](.github/workflows/release.yml) 在推送 `v*` 标签后复用构建检查，生成四个 Release APK 和 `SHA256SUMS.txt`。本版标签为 `v2.0.1`。带 `-beta`、`-alpha` 或 `-rc` 的标签会标记为预发布。手动运行时可指定 `version_name` 和 `version_code`，在非标签分支运行只上传构建产物。
