## 项目是什么

一个在 Android TV 上观看直播电视的应用，也能在安卓手机上使用。面向家里长辈：目标是让老旧设备跑得动，操作简单。

仓库已初始化 Android 工程，可构建出可安装的 APK，已在 TV 模拟器上验证选频道、换台和直播播放。

## 构建与运行

在仓库根目录执行。Gradle 用 Android Studio 自带的 JDK：

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"

./gradlew :app:assembleDebug     # 打包，产物在 app/build/outputs/apk/debug/
./gradlew :app:installDebug      # 装到已连接的设备（adb devices 可先确认）
./gradlew :app:assembleRelease   # release 构建（R8 开着，靠 proguard 规则保住 cKey 身份）
```

Android Studio 直接打开仓库根目录即可同步；首次构建约 40 秒。

**测播放必须用 release 构建验一遍**：debug 下 cKey 一定是 682，R8 改掉类名就会掉到 607 → CDN 403。
release 包要自己签名（`apksigner sign`），用哪个 key 都行。

AGP 9 内置 Kotlin 编译，不要再引入 `org.jetbrains.kotlin.android` 插件。

## 代码结构

- 单 module：`app/`。没有多模块拆分，也没有依赖注入框架。
- `data/Channel.kt`：频道数据结构和仓库，从 `assets/channels.json` 加载全部 53 个免费频道（按分组归拢）并记忆上次观看频道。
- `PlayerActivity.kt`：唯一入口和播放页壳子，启动直达上次观看频道（首次为 CCTV1），负责沉浸式全屏、保持亮屏、黑色加载遮罩、右下角频道卡片、遥控器按键与触屏手势换台、按两次返回退出和断流/失败重载调度。
- `ChannelDrawer.kt`：播放页左侧半透明选台侧边栏，确定键/菜单键呼出，支持左右切换分组（央视 / 卫视 / 国际 / 画质）、8 秒自动收起。画质那一页的档位由服务端下发。
- `UiExt.kt`：通用的 `dp()` 换算和沉浸式隐藏系统栏工具。
- `data/YspClient.kt`：请求 `liveinfo.ysp.cctv.cn`（**DLNA 通道**）拿播放地址，37 个参数，参数值原样拼进 query 不做 URL 编码。
- `data/ProgramClient.kt`：节目单的 JCE 请求和解包；`data/ProgramGuide.kt`：节目单缓存和「现在/下一档」的判断。细节见下面「节目单」一节。
- `com/qq/taf/jce/`：JCE 报文的编解码（`JceInputStream` / `JceOutputStream` / `JceStruct`）；`com/tencent/videolite/android/datamodel/cctvjce/`：节目单用到的报文结构。
- `ckey/`：cKey 生成与身份处理（`CKey.kt` / `BssIdentity.kt` / `IdentityContext.kt` / `IdentityPm.java`）。细节见下面「身份」一节。
- `player/NativePlayer.kt`：ExoPlayer 播放，换台复用同一个实例只换流；`player/VendorCodecSelector.kt` 硬解优先；`player/AudioCapability.kt` 判断某一档的音轨放不放得出来。
- `com/tencent/qqlive/tvkplayer/vinfo/ckey/`：cKey 的 JNI 桥和 guard 的 Kotlin 实现（`CKeyFacade` / `CKeyGuard` / `GuardCodec` / `comm/`）。**这些类名和 native 侧一一对应，不能改名**，见 `app/proguard-rules.pro`。

## 播放链路

1. `CKey.init()` 初始化 cKey 引擎（`GenCKey`，native）；
2. `YspClient.resolve()` 拿服务器时间 → 生成 cKey → 请求 liveinfo → 拿到一条 `_dlna.m3u8`（普通 TS）；
3. ExoPlayer 直接解，直接出画。

网页方案（WebView + `assets/player.js` + 央视频播放页）**已整体删除**，不要再捡回来：

- 网页链路的分片在 TS 层加了扰，要靠页面自带的 WASM 还原，页面还强制要求 WASM
  （`isWasmSupported()` 为假直接报 `100_wasm`）。塞给 ExoPlayer 必然绿屏，
  所以「隐藏 WebView 解析地址 + ExoPlayer」的混合方案不成立。
- 网页端慢在多付了三件事的时间：WASM 解码 + MSE 管道重建 + JS 播放器重启。

**换台实测（模拟器，release 构建）：按键到新画面 188 ~ 1000 ms。**
同一台设备 1080P 均值 434 ms、720P 均值 836 ms（各 8 次）：
画质档位对耗时没有明显影响，差的是 **CDN 首片什么时候到**，
不是代码慢也不是分辨率（拆时间轴：cKey 22 ms + liveinfo 40 ms，剩下的全在等第一个分片）。

## 身份：这条链路的唯一门槛

`liveinfo` 返回 `iretcode=0` 和一条 `playurl` **不代表能播**，CDN 会校验 cKey 里的身份，对不上直接 403。

**cKey 的长度就是身份指纹：682 放行；586 / 618 / 660 / 671 / 607 都是 403。**

`libckeygenerator.so` 会读：Context 包名、Application 类名、`/proc/self/cmdline` 进程名、
`classes.dex`、`AndroidManifest.xml`、`META-INF/*.RSA`，并写进自己 `.bss` 的固定槽位。四处都要对上：

1. `IdentityContext`：`getPackageName()` / `getApplicationInfo()` 返回服务方登记的包名 `com.cctv.yangshipin.app.androidp`；
2. `IdentityPm`：让 `getPackageInfo(登记包名)` 能查到。**必须有**，否则 native 调 `getPackageInfo` 抛 `NameNotFoundException`，
   JNI 层带 pending exception 继续跑，ART 直接 `SIGABRT` 掉整个进程；
3. `BssIdentity`：用 `sun.misc.Unsafe` 改 `.bss` 里 8 个身份槽（arm64 和 armv7 各一套偏移）；
4. `AndroidManifest.xml` 里的 `android:process="com.cctv.yangshipin.app.androidp"`：让 `/proc/self/cmdline` 带上登记的进程名。

**R8 会改掉身份**：native 会读 `classes.dex`，R8 改掉类名会让 cKey 从 682 掉到 607 → CDN 403 → 起不来。
所以 `app/proguard-rules.pro` 里 `-keep class com.yangshipin.player.** { *; }` 是**必须的**。
实测加新类（多一个 Kotlin 文件）长度仍是 682，说明它读的是类名而不是类数量或顺序，日常加代码不受影响。

**`libstdc++.so`**：新系统不再自带，`libckeygenerator.so` 会加载失败。
`CKey.ensureLibStdCxx()` 先看系统有没有，没有就从 `assets/libstdc++.so` 解一份到 `filesDir`，
用**绝对路径** `System.load()`（不放进 nativeLibraryDir，免得顶掉系统的同名库）。

**cleartext**：CDN 那边是 HTTP，`targetSdk 37` 默认禁明文，靠 `res/xml/network_security_config.xml` 放行
`ysp.cctv.cn` / `yangshipin.cn`。

包名 `com.yangshipin.player` 是占位，发布前替换。**换成正式包名不影响 cKey 身份**，
那几处身份字段是固定值，不看我们自己的包名。

## 画质

服务端在 liveinfo 的 `formats` 里下发该频道能用的画质，每条一路流：`fn`（取流参数 `defn` 的取值）、
`fnname`（界面显示名，就是官方那几句话）、流 id、`acode`（音轨编码，16 是 AVS Audio Vivid 3A）。
画质列表直接用这份清单，不要写死。默认取 `fhd`（1080P），
老设备嫌吃力可以在侧边栏最后一页降到 720P 或 540P。

- **`defn` 只能取 `formats` 里给的值。** 服务端对不认识的 `defn` 不报错，直接回退，写死的清单拿不到 `sfhd`。
- **`spacode=23` 是承重的**，改了 `formats` 里的档位就变了。
- 杜比音效那一档（`sfhd`，`acode=16`，音轨是 AVS Audio Vivid 3A，
  TS 里是私有流 `stream_type=0xD5`）**ExoPlayer 解不了**：TS 解析器不认私有流，
  取流后根本没有音频轨，只有画面。所以画质列表里不摆这一档，见 `player/AudioCapability.kt`。

## 节目单

节目单走央视频的 JCE 接口（`jacc.ysp.cctv.cn`，cmdId 25801 `TVProgramRecentList`）：
**一次请求覆盖全部频道**，每个频道给正在播出和后面两档，带开始时间和时长。
选台侧边栏里，频道名下面加一行「正在播：节目名」，正在看的那个频道再多一行「下一档 12:00 节目名」。

- 报文是 TAF/JCE 二进制，外面套一层信封：信封 = `0x13` 头 + gzip(`0x26` 框(JCE 报文)) + `0x03` 尾。
  编解码在 `com/qq/taf/jce/`，报文结构在 `com/tencent/videolite/android/datamodel/cctvjce/`，
  两个包都是 Kotlin 写的：每个字段一个 tag，写的时候按 tag 排，读的时候按 tag 找。
- **`head.appId` 必须是 `1200013`**（业务 app id）。写错的话网关一律回 404 `trpc-ret: 1002`，
  跟报文内容无关，很容易误判成「协议不对」。信封里那个 app id（1001048）填什么都收。
- 信封里的长度字段写的是**压缩前**的长度，写成压缩后的，服务端会当成报文损坏直接拒收。
- 不用登录：token 传空数组，guid 随便一个 32 位字符串都行，机器自己生成一个存着就够了。
- 服务端在 `intervalSec` 里给刷新间隔，现在是 180 秒。`ProgramGuide` 按这个缓存，
  只在打开选台侧边栏和回到前台时看一眼要不要重取，不做定时轮询。
- 节目名挤在一行里（相对字号 0.58），视图数量不变，还是每个频道一个 TextView。

节目单**不在换台的关键路径上**：取不到、过期、时间对不上，都不影响播放。

JCE 那套代码不靠反射：报文结构都是直接 new 出来填字段，所以 R8 改名、裁剪都不影响解析，
`app/proguard-rules.pro` 里不用给它留规则。

## 目标设备与约束

这些约束决定技术选型，改动前先确认没有破坏它们：

- **老旧设备**：Android TV 盒子、低端手机。CPU、内存、存储都紧张，不能按现代旗舰机标准做假设。
- **性能与占用优先**：常驻内存、启动时间、安装包体积、后台耗电都是功能的一部分。
- **老人使用**：遥控器是主要输入，文字要大，焦点要清楚，误触要可恢复。不要假设用户能看懂技术术语或复杂设置。

## 还没做

- 正式图标、TV 桌面横幅、正式应用名（现在是「央视频电视」）、正式包名与发布签名。
- 针对特定频道画质档位的逐个核验。
- 节目单只做了「正在播出 + 下一档」。整天的节目单、回看（那些「已过期/可回看」的状态是回看功能的）都没做，也没必要做。
- 换台还能再快一点：现在每次换台是「一次 liveinfo + 一次 m3u8」。可以预取下一路的 m3u8（DNS + TLS 预热）省掉握手和首包 RTT。
- 老设备解码器实测：模拟器上走的是硬解 `c2.goldfish.h264.decoder`，真机上老盒子可能落到软解。`VendorCodecSelector` 已按厂商解码器排名做了硬解优先，但没在真机验证过。
- 协议失效的降级方案：这套做法依赖央视频的私有接口和 cKey 算法，对方改协议就会失效。
  降级方案（回到网页通道或直接提示不可用）还没设计。做这个决定前，先确认符合上面的设备约束，并把结论补进这个文件。
