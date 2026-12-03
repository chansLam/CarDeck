# CarDeck

**CarDeck** 适配长安 CS75 Plus 2020 款车机（Android 4.4，API 19），不保证兼容其它系统。基础是桌面、桌面设置和 CarPlay；SystemUI 与电视直播按需选配。既可以只替换桌面、保留原厂 SystemUI，也可以接管系统界面。两个可选模块自由组合，共 4 个发行包。

当前版本 **v0.1.0**（`versionCode = 1`）是项目初始化基线。变更记录见 [CHANGELOG.md](CHANGELOG.md)。

---

## 模块

### 基础

每个发行包都包含这三项：桌面、桌面设置、CarPlay。

- **桌面（`launcher`）**：横向全屏主桌面。组件页包括车辆信息、胎压、空调、媒体、导航、天气和手机互联；应用网格按 4/5/6 列与 2/3/4 行自适应；另有侧边快捷轨道、动态壁纸和系统状态图标。
- **桌面设置（`softsettings`）**：主题与环境光、本地 / 在线壁纸、桌面布局预览、自定义图标、CarPlay 连接设置、带 Tab 补全的调试终端。可一键生成隐私脱敏诊断报告，内容覆盖健康自检、进程、服务、权限、OEM 车机状态、各模块运行信息、CarPlay 诊断，以及 `boot.log`、`diag.log` 和 `logcat`。报告可导出到 U 盘、在应用内预览，或通过局域网扫码下载。
- **CarPlay（`carplay`）**：独立 `:carplay` 进程，支持有线 USB 与无线连接。包含 `libopus` 音频、`lwIP` 用户态网络中继、仪表导航转发、方向盘按键和日夜间模式联动。进入画面后直接显示视频，不展示加载动画和阶段提示；连接失败时提供重试和返回桌面。对外设备名、默认热点名称为 CarDeck。

### 可选模块

| 模块 | 进程 | 能力 |
| --- | --- | --- |
| `systemui` | 主进程中的 `SystemUIService` | 下拉控制中心、通知、空调面板、亮度 / 音量 / 大灯高度 HUD、手势导航、最近任务 |
| `tv` | `:tv` | M3U / TXT 直播源、频道分类、同频道多线路容灾、收藏，以及面向 Android 4.4 的本地 HLS/HTTPS 流代理 |

---

## 发行组合

| 版本标签 | `-Pmodules` | 包含内容 | Release 包名 | `sharedUserId` | `persistent` | 场景 |
| --- | --- | --- | --- | --- | --- | --- |
| `desktop` | `desktop` | 桌面 + 桌面设置 + CarPlay | `com.cardeck.launcher` | `android.uid.system` | `false` | 只替换桌面，保留原厂 SystemUI |
| `desktop-tv` | `desktop,tv` | 基础 + 电视直播 | `com.cardeck.launcher` | `android.uid.system` | `false` | 独立桌面，带 IPTV |
| `desktop-systemui` | `desktop,systemui` | 基础 + SystemUI | `com.android.systemui` | `android.uid.system` | `true` | 替换 SystemUI |
| `full` | `all`（默认） | 全部模块 | `com.android.systemui` | `android.uid.system` | `true` | 完整版本 |

参数别名：`base` 等于 `desktop`，`full` 等于 `all`。Debug 包名追加 `.avd`，默认 `sharedUserId` 为 `android.uid.systemui.avd`。界面上的应用名是 CarDeck。`-Pmodules` 只接受 `all`、`full`、`desktop`、`base`、`systemui`、`tv`。

---

## 安装

1. 停车并断开 CarPlay。从 GitHub Release 下载对应 APK，用 `SHA256SUMS.txt` 核对。
2. 安装前先用 ES 文件浏览器把 `/system/app` 里的原厂文件备份出来，尤其是 `systemui.apk`。出现问题时把备份复制回去即可回滚。
3. 用 ES 文件浏览器把 APK 复制到 `/system/app`。`desktop` 和 `desktop-tv` 可以单独安装，不必替换原厂系统界面。
4. `desktop-systemui` 和 `full` 必须替换该目录中的 `systemui.apk`，然后重启车机。

## 使用

- **桌面**：按主页键进入。左右切换车辆、胎压、空调、媒体、导航、天气和手机互联，应用网格按屏幕自适应，侧边轨道放常用应用。
- **桌面设置**：在应用列表中打开「桌面设置」。可切换经典、运动、简约和日间、夜间、自动，更换本地或在线壁纸，预览布局，替换应用图标，并管理 CarPlay 连接。
- **CarPlay**：从桌面的手机互联卡片进入。设备名和默认热点名是 CarDeck，支持 USB 有线与无线。进入后直接显示手机画面；失败时可重试或返回桌面。连接前先关闭其他投屏。有线连接时系统可能弹出 USB 授权。
- **诊断**：在桌面设置中生成已脱敏的诊断报告，可导出到 U 盘、在应用内预览，或用手机扫码下载。
- **系统界面**：安装带 SystemUI 的包后，下拉可打开控制中心、通知、空调，以及音量、亮度和大灯高度。
- **电视直播**：安装带直播的包后，从应用列表进入，添加 M3U 或 TXT 源。同一频道可切换线路。
- **更新**：桌面设置里可以打开「有更新时提示」。打开后回到桌面每天最多提示一次，下载到 `/sdcard/Download`，不会自动写入 `/system/app`。关闭后只能手动检查。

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
├── tools/              # 本地批量打包（build_packages.ps1）
├── scripts/            # 项目主页生成（build_site.py）
├── site/               # GitHub Pages 主页
└── .github/workflows/  # 测试、4 个发行包与主页发布
```

---

## 构建

| 依赖 | 要求 | 说明 |
| --- | --- | --- |
| JDK | 17+，推荐 21 | Gradle 9.5 需要 JVM 17+；源码目标为 Java 11 |
| Android SDK | `compileSdk = 37`，`minSdk = 19` | `local.properties` 的 `sdk.dir`，或环境变量 `ANDROID_HOME` |
| Android NDK | `25.2.9519653`（r25c） | 用于 Android 4.4 的原生库 |
| Python | 3.8+ | 首次构建 `:carplay-shared` 时拉取固定版本的 `libopus` 与 `lwip` |

Android 4.4 使用的 TLS 根证书随仓库提交：`common/assets/cacerts/ca-bundle.pem`、`common/assets/cacerts/ca-bundle.manifest.json`、`launcher/res/raw/cardeck_ca_bundle.pem`、`carplay/common/src/main/res/raw/update_ca_bundle.pem`。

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
| `-PsharedUserId` | `-PsharedUserId=` | 覆盖 `sharedUserId`；空值会去掉该属性，便于非系统签名安装 |
| `-Ppersistent` | `-Ppersistent=false` | 覆盖 `android:persistent` |
| `-PversionName` | `-PversionName=0.1.0` | 覆盖 `versionName` |
| `-PversionCode` | `-PversionCode=1` | 覆盖 `versionCode` |
| `-PtargetSdk` | `-PtargetSdk=23` | 模拟器或预览时抬高 `targetSdk` |
| `-PavdX86` | `-PavdX86` | Debug 包额外打入 `x86` 原生库 |

### 一次打出 4 个包

```powershell
powershell -ExecutionPolicy Bypass -File tools/build_packages.ps1

powershell -ExecutionPolicy Bypass -File tools/build_packages.ps1 `
  -BuildType debug `
  -Combinations desktop, "desktop,tv", all
```

默认把 4 个 Release APK 写到 `build/packages/`。

---

## 测试与发布

```powershell
.\gradlew.bat :carplay-common:testDebugUnitTest :carplay-shared:test :app:testDebugUnitTest

.\gradlew.bat :app:testDebugUnitTest -Pmodules=desktop
.\gradlew.bat :app:testDebugUnitTest -Pmodules=desktop,tv
```

项目主页由 [`scripts/build_site.py`](scripts/build_site.py) 根据 `site/config.json` 和 `CHANGELOG.md` 生成到 `site/index.html`。推送到 `main` / `master` 后，[`.github/workflows/pages.yml`](.github/workflows/pages.yml) 把它发布到 GitHub Pages。页面列出四个发行包，并链到对应 Release APK。

[`.github/workflows/android.yml`](.github/workflows/android.yml) 在推送到 `main` / `master` 以及 Pull Request 上跑单元测试并编译 Debug 包。[`.github/workflows/release.yml`](.github/workflows/release.yml) 在推送 `v*` 标签后复用这套检查，再为每个支持的模块组合各打一个 Release APK：`desktop`、`desktop-tv`、`desktop-systemui`、`full`。产物带 `SHA256SUMS.txt`，发布说明取自 `CHANGELOG.md`。例如 `git tag v0.1.0 && git push origin v0.1.0`。带 `-beta`、`-alpha` 或 `-rc` 的标签会标成 Pre-release。`workflow_dispatch` 可在 Actions 页面手动指定 `version_name` 和 `version_code`；不在标签上触发时只上传构建产物，不创建 Release。

需要 CI 签名或打入离线 MFi 时，在仓库 Secrets 中配置：

| Secret | 内容 |
| --- | --- |
| `CarDeck_KEYSTORE_BASE64` | `platform.jks` 的 Base64 |
| `CarDeck_KEYSTORE_PASSWORD` | Keystore 密码，默认可省略（`android`） |
| `CarDeck_KEY_ALIAS` | 密钥别名，默认可省略（`platform`） |
| `CarDeck_KEY_PASSWORD` | 密钥密码，默认可省略（`android`） |
| `CarDeck_OFFLINE_MFI_IDENTITY_BASE64` | `identity.pk8` 的 Base64 |
| `CarDeck_OFFLINE_MFI_CERT_BASE64` | `certificate.p7b` 的 Base64 |
