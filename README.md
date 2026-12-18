<div align="center">

<img src="design/zentv-logo.png" width="220" alt="ZenTV" />

<br />

**Android TV 与安卓手机上的轻量直播电视应用**

免登录 · 零广告 · 低内存 · 老旧电视盒子流畅运行

[![Release][badge-release]][link-release]&nbsp;
[![Downloads][badge-downloads]][link-downloads]&nbsp;
[![Android][badge-platform]][link-release]&nbsp;
[![Kotlin][badge-kotlin]][link-kotlin]&nbsp;
[![License][badge-license]][link-license]

[界面预览](#界面预览) &nbsp;·&nbsp; [核心特性](#核心特性) &nbsp;·&nbsp; [操作指南](#操作指南) &nbsp;·&nbsp; [安装下载](#安装与更新) &nbsp;·&nbsp; [更新记录](CHANGELOG.md)

</div>

---

## 界面预览

### Android TV

| 左侧选台栏与实时预览 | 右侧 7 天节目单 |
| :---: | :---: |
| ![电视端左侧选台栏与实时预览](docs/screenshots/tv-drawer.webp) | ![电视端右侧 7 天节目单](docs/screenshots/tv-guide.webp) |
| **回看与平滑进度定位** | **播放与设备设置** |
| ![电视端回看与进度定位](docs/screenshots/tv-catchup.webp) | ![电视端设置页](docs/screenshots/tv-settings.webp) |

### Android 手机（横屏）

| 全屏播放与进度控制栏 | 选台列表与频道收藏 |
| :---: | :---: |
| ![手机端全屏播放与控制栏](docs/screenshots/phone-player.webp) | ![手机端选台与收藏](docs/screenshots/phone-drawer.webp) |

## 核心特性

- **53 个免费直播频道**：央视 / 卫视分组（收藏后自动出现「收藏」），冷启动直达上次观看频道（默认 CCTV1）。
- **左右对称面板与实时预览**：左侧选台与设置、右侧 7 天节目单，两者互斥；展开任意一侧时，直播画面与浮层平滑缩至另一侧预览。
- **实时 EPG 与频道快照**：全频道实时节目单、当前进度、下一档预告与跨午夜衔接；选台列表附带实时画面快照（3 MB LRU 缓存，退后台自动释放）。
- **7 天回看与秒级定位**：38 个频道支持 7 天内已播与在播节目从头回看；已加载窗口内直接 `seekTo` 秒级跳转，在播节目回看常驻显示已播区间与实时直播位置竖线。
- **低延迟换台与长播稳定**：浏览短暂停顿自动预取流地址并预热连接，无缝衔接至首帧出画；播放票据到期前静默续期，内置硬解稳定性排序、异常自动切换与断网恢复重连。
- **轻量体积与完整设置**：单架构 APK 约 1.2 MB（通用包约 1.7 MB），仅依赖 Media3 ExoPlayer；支持画质、解码方式、画面比例、右上角常显时钟与电视端开机自启。
- **静默应用内更新**：后台静默检查 GitHub Releases，设置页内自动匹配本机架构，校验 SHA-256 与签名后调起系统安装。
- **手机端触屏与画中画**：横屏支持亮度/音量滑动、双击切比例、边缘横滑拉出双侧面板，以及 Android 8.0+ 原生画中画小窗。

## 操作指南

### 电视遥控器

| 场景 | 按键 | 说明 |
| --- | --- | --- |
| 换台 | <kbd>上</kbd> / <kbd>下</kbd>、<kbd>频道 +/-</kbd> | 切换上/下一个频道，**长按**连续快切 |
| 左侧选台栏 | <kbd>确定</kbd> / <kbd>菜单</kbd> | 打开左侧选台栏（<kbd>返回</kbd> / <kbd>菜单</kbd> 收起） |
| 选台栏内 | <kbd>上</kbd> / <kbd>下</kbd>、<kbd>左</kbd> / <kbd>右</kbd>、长按 <kbd>确定</kbd> | 上下预览换台；左右切分组（只翻页不误切当前频道）；**长按确定**收藏或取消收藏 |
| 右侧节目单 | 直播态按 <kbd>右</kbd>、空闲回看态**连按两下** <kbd>右</kbd>、或 <kbd>指南</kbd> | 打开当前频道 7 天节目单（<kbd>返回</kbd> / <kbd>菜单</kbd> / <kbd>指南</kbd> 或面板内**连按两下** <kbd>左</kbd> 收起） |
| 节目单内 | <kbd>上</kbd> / <kbd>下</kbd>、<kbd>左</kbd> / <kbd>右</kbd>、连按两下 <kbd>左</kbd>、<kbd>确定</kbd> | 上下选档（高亮焦点行与正在播/回看行清晰区分）；单按左右**按天跳转**并顶齐日期标题（自动跳过不可回看日期）；**快速连按两下左**收起面板；<kbd>确定</kbd> 收起面板并从片头回看 |
| 回看与快进 | 全屏按 <kbd>左</kbd>；回看中按 <kbd>左</kbd> / <kbd>右</kbd> | 直播态按左直接落到「回退 1 分钟」进回看；回看态单按左右 ±10 秒、长按按时长平缓加速（按节目总长封顶）；空闲回看态快速连按两下右改为打开节目单；松手 1.4 秒自动生效或按 <kbd>确定</kbd> 立即生效，<kbd>返回</kbd> 取消 |
| 回到直播 | 回看中按 <kbd>返回</kbd> | 一键回到实时直播（快进至直播边，或选节目单里今天「正在播」下方的「回到直播」同样有效） |
| 节目信息浮层 | <kbd>信息</kbd> | 开关全屏节目信息与进度条 |
| 退出应用 | 2 秒内连按两次 <kbd>返回</kbd> | 退出应用（有面板打开时先收起面板，回看中先回直播） |

> [!TIP]
> 设置页位于左侧选台栏最后一页（画质、解码方式、画面比例、时间显示、开机自启、版本更新）。进入后光标默认停在顶部「设置」标签，按 <kbd>下</kbd> 进入选项格；第一下 <kbd>确定</kbd> 生效并保存，再按一下已生效项收起面板（「版本更新」按确定直接执行检查/下载/安装）。

### 手机触屏（横屏）

| 场景 | 手势 / 点击 | 说明 |
| --- | --- | --- |
| 控制栏与进度 | 全屏**轻点** | 显隐节目信息与进度控制栏（未出画或断流时轻点直接打开选台栏） |
| 左侧选台栏 | **向右横滑**，或点左上角 `☰ 频道名` | 跟手拉出选台栏，滚轮惯性浏览、点击频道切换，点右侧星星收藏；点顶部画质标签直达设置页 |
| 右侧节目单 | **右半屏往中间滑**，或点 `● 回看中` 标签 | 跟手拉出当前频道 7 天节目单（预留右边缘系统返回区），按天点选回看，点选后保留面板方便继续挑选 |
| 收起面板 | 面板上反向横滑 / 点另一侧画面 / <kbd>返回</kbd> | 选台栏向左滑收起，节目单向右滑收起，画面与浮层同步归位 |
| 回看与回到直播 | 点选/拖动进度条 / 点「回到直播」 | 全屏浮层可直接点选或拖动进度条（按住即给缩放与触觉反馈，松手立即生效）；全屏点右下角「回到直播」、节目单展开时点右上角「回到直播」，或按 <kbd>返回</kbd> 回到实时直播 |
| 亮度与音量 | 左半屏 / 右半屏上下滑 | 左侧调亮度，右侧调媒体音量（顶底边缘留有防误触死区） |
| 画面比例 | 全屏**双击** | 循环切换适应 / 铺满 / 拉伸，也可在设置页选择 |
| 画中画与退出 | 返回桌面 / 2 秒内连按两次 <kbd>返回</kbd> | 播放中离开应用自动进入画中画（Android 8.0+）；连按两次返回退出 |

## 安装与更新

支持 **Android 5.0（API 21）** 及以上的电视盒子与安卓手机，打开默认横屏。首次安装前往 [GitHub Releases][link-release] 下载最新 APK（附带 `SHA256SUMS.txt` 校验文件）：

| 安装包变体 | 适用设备 | 参考体积 |
| --- | --- | --- |
| `universal`（推荐） | 通用包，包含 64 位与 32 位，不确定设备架构直接选它 | ~1.7 MB |
| `arm64-v8a` | 64 位 ARM 手机与现代电视盒子 | ~1.2 MB |
| `armeabi-v7a` | 老旧 32 位 ARM 电视盒子 | ~1.2 MB |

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

[badge-release]:   https://img.shields.io/github/v/release/27Aaron/ZenTV?style=for-the-badge&logo=github&logoColor=fff&label=release&labelColor=000000&color=D85A30
[badge-downloads]: https://img.shields.io/github/downloads/27Aaron/ZenTV/total?style=for-the-badge&logo=github&logoColor=fff&label=downloads&labelColor=000000&color=D85A30
[badge-platform]:  https://img.shields.io/badge/5.0%2B-fff?style=for-the-badge&logo=android&logoColor=378ADD&label=Android&labelColor=000000&color=378ADD
[badge-kotlin]:    https://img.shields.io/badge/Kotlin-fff?style=for-the-badge&logo=kotlin&logoColor=7F77DD&label=lang&labelColor=000000&color=7F77DD
[badge-license]:   https://img.shields.io/badge/GPL--3.0-fff?style=for-the-badge&logo=opensourceinitiative&logoColor=fff&label=license&labelColor=000000&color=1D9E75

[link-release]:    https://github.com/27Aaron/ZenTV/releases/latest
[link-downloads]:  https://github.com/27Aaron/ZenTV/releases
[link-kotlin]:     https://kotlinlang.org
[link-license]:    LICENSE
