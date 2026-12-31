<div align="center">

<p><img src="design/zentv-logo.png" width="220" alt="ZenTV" /></p>

<p><img src="https://raw.githubusercontent.com/27Aaron/27Aaron/main/assets/dividers/laser.svg" width="520" alt="" /></p>

**Android TV 与安卓手机轻量直播电视应用**

免登录 · 零广告 · 实时 EPG · 7 天回看

<p>
  <a href="https://github.com/27Aaron/ZenTV/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/github/v/release/27Aaron/ZenTV?style=for-the-badge&logo=github&logoColor=F2F2F4&label=release&labelColor=1B1B1D&color=F29A94" /><source media="(prefers-color-scheme: light)" srcset="https://img.shields.io/github/v/release/27Aaron/ZenTV?style=for-the-badge&logo=github&logoColor=2B2A2C&label=release&labelColor=F7F2EE&color=CE514F" /><img alt="Release" src="https://img.shields.io/github/v/release/27Aaron/ZenTV?style=for-the-badge&logo=github&logoColor=F2F2F4&label=release&labelColor=1B1B1D&color=F29A94" /></picture></a>
  <a href="https://github.com/27Aaron/ZenTV/releases"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/github/downloads/27Aaron/ZenTV/total?style=for-the-badge&logo=github&logoColor=F2C478&label=downloads&labelColor=1B1B1D&color=F29A94" /><source media="(prefers-color-scheme: light)" srcset="https://img.shields.io/github/downloads/27Aaron/ZenTV/total?style=for-the-badge&logo=github&logoColor=B8781C&label=downloads&labelColor=F7F2EE&color=CE514F" /><img alt="Downloads" src="https://img.shields.io/github/downloads/27Aaron/ZenTV/total?style=for-the-badge&logo=github&logoColor=F2C478&label=downloads&labelColor=1B1B1D&color=F29A94" /></picture></a>
  <a href="https://github.com/27Aaron/ZenTV/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/badge/Android-5.0%2B-F29A94?style=for-the-badge&logo=android&logoColor=8BC799&labelColor=1B1B1D" /><source media="(prefers-color-scheme: light)" srcset="https://img.shields.io/badge/Android-5.0%2B-CE514F?style=for-the-badge&logo=android&logoColor=3D8051&labelColor=F7F2EE" /><img alt="Android 5.0+" src="https://img.shields.io/badge/Android-5.0%2B-F29A94?style=for-the-badge&logo=android&logoColor=8BC799&labelColor=1B1B1D" /></picture></a>
  <a href="https://kotlinlang.org"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/badge/lang-Kotlin-F29A94?style=for-the-badge&logo=kotlin&logoColor=C2A2E8&labelColor=1B1B1D" /><source media="(prefers-color-scheme: light)" srcset="https://img.shields.io/badge/lang-Kotlin-CE514F?style=for-the-badge&logo=kotlin&logoColor=7D5EA0&labelColor=F7F2EE" /><img alt="Kotlin" src="https://img.shields.io/badge/lang-Kotlin-F29A94?style=for-the-badge&logo=kotlin&logoColor=C2A2E8&labelColor=1B1B1D" /></picture></a>
  <a href="LICENSE"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/badge/license-GPL--3.0-F29A94?style=for-the-badge&logo=opensourceinitiative&logoColor=84CCCA&labelColor=1B1B1D" /><source media="(prefers-color-scheme: light)" srcset="https://img.shields.io/badge/license-GPL--3.0-CE514F?style=for-the-badge&logo=opensourceinitiative&logoColor=2E8088&labelColor=F7F2EE" /><img alt="GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-F29A94?style=for-the-badge&logo=opensourceinitiative&logoColor=84CCCA&labelColor=1B1B1D" /></picture></a>
</p>

[界面预览](#界面预览) &nbsp;·&nbsp; [核心特性](#核心特性) &nbsp;·&nbsp; [操作指南](#操作指南) &nbsp;·&nbsp; [安装与更新](#安装与更新) &nbsp;·&nbsp; [更新记录](CHANGELOG.md)

</div>

## 界面预览

### Android TV

| 左侧选台栏与实时预览 | 右侧 7 天节目单 |
| :---: | :---: |
| <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/tv-drawer-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/screenshots/tv-drawer-light.webp" /><img alt="电视端左侧选台栏与实时预览" src="docs/screenshots/tv-drawer-dark.webp" /></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/tv-guide-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/screenshots/tv-guide-light.webp" /><img alt="电视端右侧 7 天节目单" src="docs/screenshots/tv-guide-dark.webp" /></picture> |
| **回看与平滑进度定位** | **播放与设备设置** |
| <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/tv-catchup-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/screenshots/tv-catchup-light.webp" /><img alt="电视端回看与进度定位" src="docs/screenshots/tv-catchup-dark.webp" /></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/tv-settings-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/screenshots/tv-settings-light.webp" /><img alt="电视端设置页" src="docs/screenshots/tv-settings-dark.webp" /></picture> |

### Android 手机（横屏）

| 全屏播放与进度控制栏 | 选台列表与频道收藏 |
| :---: | :---: |
| <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/phone-player-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/screenshots/phone-player-light.webp" /><img alt="手机端全屏播放与控制栏" src="docs/screenshots/phone-player-dark.webp" /></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/phone-drawer-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/screenshots/phone-drawer-light.webp" /><img alt="手机端选台与收藏" src="docs/screenshots/phone-drawer-dark.webp" /></picture> |

## 核心特性

- **53 个免费直播频道**：央视 / 卫视分组并支持频道收藏，冷启动直达上次观看频道（默认 CCTV1）。
- **实时 EPG 与 7 天回看**：全频道实时节目单、当前进度与下一档预告；38 个频道支持 7 天内已播与在播节目回看，已缓冲区间内秒级定位。
- **双侧面板与实时预览**：左侧选台与设置、右侧 7 天节目单，展开任一侧时直播画面平滑缩至另一侧预览，选台列表附带实时频道快照。
- **低延迟换台与稳定播放**：浏览选台时自动预取并预热流连接，内置硬解容错切换与断网自动重连。
- **轻量体积与完整设置**：单架构 APK 约 1.0–1.1 MB（通用包约 1.5 MB），仅依赖 Media3 ExoPlayer；支持画质、解码方式、画面比例、时间显示、网速显示、电视端开机自启，以及应用内静默更新（自动匹配架构并校验 SHA-256 与签名）。
- **手机触屏与画中画**：横屏支持亮度/音量滑动、双击切比例、边缘横滑唤出双侧面板，以及 Android 8.0+ 原生画中画。

## 操作指南

### 电视遥控器

| 场景 | 按键 | 说明 |
| --- | --- | --- |
| 换台 | <kbd>上</kbd> / <kbd>下</kbd>、<kbd>频道 +/-</kbd> | 切换频道，**长按**连续快切 |
| 左侧选台栏 | <kbd>确定</kbd> / <kbd>菜单</kbd> | 打开或收起选台栏（<kbd>返回</kbd> 也可收起） |
| 选台与收藏 | <kbd>上</kbd> / <kbd>下</kbd>、<kbd>左</kbd> / <kbd>右</kbd>、长按 <kbd>确定</kbd> | 上下预览换台，左右切换分组，**长按确定**收藏/取消收藏 |
| 右侧节目单 | 直播按 <kbd>右</kbd>、回看**连按两下** <kbd>右</kbd>、或 <kbd>指南</kbd> | 打开 7 天节目单（<kbd>返回</kbd> / <kbd>指南</kbd> 或面板内**连按两下** <kbd>左</kbd> 收起） |
| 节目单选档 | <kbd>上</kbd> / <kbd>下</kbd>、<kbd>左</kbd> / <kbd>右</kbd>、<kbd>确定</kbd> | 上下选节目，左右按天跳转，<kbd>确定</kbd> 从头回看 |
| 回看与快进 | 全屏按 <kbd>左</kbd>；回看中按 <kbd>左</kbd> / <kbd>右</kbd> | 直播按左回退 1 分钟进回看；回看中单按 ±10 秒、长按加速，松手自动生效或按 <kbd>确定</kbd> 确认，<kbd>返回</kbd> 取消 |
| 回到直播 | 回看中按 <kbd>返回</kbd> | 一键返回实时直播（节目单内选择「回到直播」同样有效） |
| 信息浮层 | <kbd>信息</kbd> | 开关全屏节目信息与进度条 |
| 退出应用 | 2 秒内连按两次 <kbd>返回</kbd> | 退出应用（有面板先收起，回看中先回直播） |

> [!TIP]
> 设置页位于左侧选台栏最后一页，涵盖画质、解码方式、画面比例、时间显示、网速显示、开机自启与版本更新；按 <kbd>确定</kbd> 立即生效，再按一次已生效项即可收起面板。

### 手机触屏（横屏）

| 场景 | 手势 / 点击 | 说明 |
| --- | --- | --- |
| 信息与控制栏 | 全屏**轻点** | 显隐节目信息与进度栏（未出画或断流时直接打开选台栏） |
| 左侧选台栏 | **向右横滑**，或点左上角 `☰ 频道名` | 滑动浏览选台、点星标收藏，点顶部画质标签直达设置页 |
| 右侧节目单 | **右半屏向左滑**，或点 `● 回看中` 标签 | 打开 7 天节目单，按天点选回看 |
| 收起面板 | 面板内反向横滑 / 点另一侧画面 / <kbd>返回</kbd> | 收起当前面板并恢复全屏 |
| 回看与回直播 | 点击或拖动进度条 / 点「回到直播」 | 精准定位回看进度，点「回到直播」或按 <kbd>返回</kbd> 回到实时直播 |
| 亮度与音量 | 左半屏 / 右半屏上下滑 | 左侧调亮度，右侧调媒体音量 |
| 画面比例 | 全屏**双击** | 在适应 / 铺满间快速切换（拉伸位于设置页） |
| 画中画与退出 | 返回桌面 / 2 秒内连按两次 <kbd>返回</kbd> | 播放中退后台自动进入画中画（Android 8.0+），连按两次返回退出 |

## 安装与更新

支持 **Android 5.0（API 21）** 及以上的电视盒子与安卓手机，打开默认横屏。首次安装前往 [GitHub Releases](https://github.com/27Aaron/ZenTV/releases/latest) 下载最新 APK（附带 `SHA256SUMS.txt` 校验文件）：

| 安装包变体 | 适用设备 | 参考体积 |
| --- | --- | --- |
| `universal`（推荐） | 通用包，包含 64 位与 32 位，不确定设备架构直接选它 | ~1.5 MB |
| `arm64-v8a` | 64 位 ARM 手机与现代电视盒子 | ~1.1 MB |
| `armeabi-v7a` | 老旧 32 位 ARM 电视盒子 | ~1.0 MB |

后续版本可直接在左侧选台栏 **设置 → 版本更新** 内自动匹配架构、校验并安装。

## 从源码构建

<details>
<summary>展开构建环境与 Gradle 命令</summary>

环境需要 **JDK 21** 与 **Android SDK**（仓库内置 `flake.nix`，安装了 Nix 的环境可直接 `nix develop` 进入开发 Shell，无需手动配置 `JAVA_HOME`）。

```bash
# 打包 Debug APK（产物在 app/build/outputs/apk/debug/）
./gradlew :app:assembleDebug

# 安装到已连接的 ADB 设备
./gradlew :app:installDebug

# 打包 Release APK（开启 R8 混淆与资源压缩，按 ABI 输出三份 APK）
./gradlew :app:assembleRelease

# 运行单元测试与 Lint 检查
./gradlew :app:testDebugUnitTest
./gradlew :app:lintDebug
```

> Release 签名可通过根目录未跟踪的 `keystore.properties` 或环境变量 `ZENTV_KEYSTORE_FILE` / `ZENTV_KEYSTORE_PASSWORD` / `ZENTV_KEY_ALIAS` / `ZENTV_KEY_PASSWORD` 配置；未配置时输出未签名包。

</details>

## 开源协议

本项目基于 [GNU General Public License v3.0](LICENSE) 开源。完整更新历史见 [CHANGELOG.md](CHANGELOG.md)。
