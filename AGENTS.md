## 项目是什么

在 Android TV 上看直播电视的应用，安卓手机上也能用（横屏）。面向家里长辈：老旧设备跑得动，操作简单。

仓库是可构建的 Android 工程，产出可安装的 APK，已在电视和手机模拟器上验证过选台、换台和直播播放。

## 构建与运行

在仓库根目录执行。Gradle 用 Android Studio 自带的 JDK：

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"

./gradlew :app:assembleDebug      # 打包，产物在 app/build/outputs/apk/debug/
./gradlew :app:installDebug       # 装到已连接的设备（adb devices 可先确认）
./gradlew :app:assembleRelease    # release 构建（R8 开着，靠 proguard 规则保住 cKey 身份）
./gradlew :app:testDebugUnitTest  # 电脑上跑的单元测试（JCE 编解码、节目单、快照、解码器排序、布局规则），不进安装包
./gradlew :app:lintDebug          # lint。例外都登记在 app/lint.xml，每一条都写了理由
```

Android Studio 直接打开仓库根目录即可同步；首次构建约 40 秒。

**开发环境可以用 `flake.nix`**：`nix develop` 进去之后 JDK 21、`adb`、`apksigner` 都在 PATH 里，
不用开 Android Studio，也不用设 `JAVA_HOME`；重生成图标时用 `nix develop .#icons`（带 Pillow 和 numpy 的 Python）。
**`flake.nix` 和 `flake.lock` 必须是 git 跟踪的文件**：nix 只看得到 git 跟踪的文件，新加的还没 `git add` 的话 `nix develop` 会报找不到。

**测播放必须用 release 构建验一遍**：debug 下 cKey 一定是 682，R8 改掉类名就会掉到 607 → CDN 403。
在根目录放未跟踪的 `keystore.properties` 或设 `ZENTV_KEYSTORE_*` 环境变量后，`assembleRelease` 直接产出已签名的 APK；
没配时产出 `app-*-release-unsigned.apk`（可手动 `apksigner sign`）。

**release 按 ABI 拆成三份**（`splits.abi` + `isUniversalApk`）：`arm64-v8a`（64 位 ARM）和 `armeabi-v7a`（32 位 ARM）各一份，
外加一份两个都带的通用包。通用包 1.7 MB，单独一份 1.2 MB 左右，省得不多，主要是不用让人为架构发愁。
`installDebug` 只会给设备装匹配的那一份，开发流程不受影响。
`.github/workflows/release.yml` 认 `output-metadata.json` 里的输出，发布时改名成 `ZenTV-<tag>-<架构>.apk`，
三个包加一份 `SHA256SUMS.txt` 一起挂到 Release 上。

AGP 9 内置 Kotlin 编译，不要再引入 `org.jetbrains.kotlin.android` 插件。AGP 9 也不再压缩 PNG，位图存成什么样子就原样进包。
Gradle 发行包的 SHA-256 写在 `gradle/wrapper/gradle-wrapper.properties` 里，换版本时照着发布页一起改。

### VSCode 的 Kotlin 插件

插件（JetBrains 的 Kotlin LSP）的「问题」面板比命令行编译严，面板要保持干净：
它报的检查项大多只在插件里有，`compileDebugKotlin` 不报的不代表面板不报（清理这批警告之前面板里有 15 条，命令行只报出其中 1 条）。
改完 Kotlin 代码（包括 `.gradle.kts`）跑一遍，有警告时退出码是 1：

```bash
python3 tools/kotlin-warnings/lspdiag.py                  # 仓库里全部 .kt 和 .kts，约 5 秒
python3 tools/kotlin-warnings/lspdiag.py 文件 [文件 ...]   # 只查这几个
```

它连的是插件已经在跑的语言服务，所以要先在 VSCode 里打开这个仓库。
修掉一条常常会露出下一条（把 `init` 块里的声明和赋值合并之后，下一条又被标出来），所以改完要再跑，到 0 为止。
写新代码时避开它常报的几样：`for (i in 0 until xs.size)` 配 `xs[i]`（用 `withIndex()`）、空的 `if` 分支、
`Enum.values()`（用 `entries`）、`if (x.isEmpty()) a else x`（用 `ifEmpty`）、编译器能证明多余的非空判断，
以及 `*.gradle.kts` 里从 Java 调用推出来的值不写类型。
有两处去不掉、只能压掉，理由写在代码里：`TRIM_MEMORY_RUNNING_LOW`（Android 14 及以前还会发）和
自定义 `Drawable` 的 `getOpacity()`（基类里它还是抽象方法）。

模拟器上有两个已知现象，都不是应用的 bug：

- **API 37 手机镜像**：`c2.goldfish.h264.decoder` 建得起来、一喂就报错（镜像的 SELinux 策略拦住了硬解服务）。
  应用会自动换软解，能看，但在这上面测不出硬解的表现。
- **API 34 电视镜像**：分辨率变小（1080P → 720P）时，模拟器硬解的新画面按原始像素画在左上角，
  四周残留切换前的旧画面。同一个应用换成软解不复现。

## 代码结构

单 module：`app/`，没有多模块拆分，也没有依赖注入框架。
界面上的文字直接写在代码里（只有中文）；`res/values/strings.xml` 里只有应用名 `ZenTV`，给清单和启动器用。

- `data/Channel.kt`：频道数据结构和仓库，从 `assets/channels.json` 加载全部 53 个免费频道（按分组归拢），记住上次观看的频道和上次选的画质。
- `data/Http.kt`：取流和节目单共用的 HTTP：UA、超时、响应体上限只在这里定一次。阻塞调用，只能在后台线程用。
- `data/YspClient.kt`：请求 `liveinfo.ysp.cctv.cn`（**DLNA 通道**）拿播放地址，37 个参数，参数值原样拼进 query 不做 URL 编码。
- `data/ProgramClient.kt`：节目单的 JCE 请求和解包；`data/ProgramGuide.kt`：节目单缓存和「现在/下一档」的判断；
  `data/DailyProgramClient.kt`：临近跨日和半夜时按需拉某个频道的单日全天节目单（次日兜底、跨日还在播的那档）。
- `data/SnapshotLoader.kt`：侧边栏节目快照的加载与缓存：降采样到 320×180、按字节计的 3 MB LRU、60 秒静默刷新、相同 URL 并发去重；退后台或内存吃紧时 `trim()` 连缓存和排队任务一起放掉。
- `data/PlaybackSettings.kt`：按设备记住解码方式和画面比例（`ysp_prefs` 里的 `decoder_mode` / `aspect_mode`）。
- `PlayerActivity.kt`：唯一入口和播放页壳子，启动直达上次观看频道（首次为 CCTV1），负责沉浸式全屏、保持亮屏、
  黑色加载遮罩、底部居中的频道卡片、全屏画面按比例铺、遥控器按键与触屏手势、按两次返回退出、自动恢复和重试退避。
  手机触屏：左半屏上下滑调亮度、右半屏上下滑调音量（`LevelGesture` 换算、`LevelIndicator` 显示），轻点开侧边栏。
  侧边栏首帧出来 1.5 秒后在空闲时预建视图树（不绑缩略图、不发请求），第一次按菜单键不用现场造视图：
  实测建视图在按键路径上要 25 ms（嵌套 100 多个视图），挪走后第一次打开只花重绑的 1~2 ms，老盒子上差距按倍数放大。
  退后台、`onTrimMemory`/`onLowMemory` 时释放快照；根布局尺寸变化时重排侧边栏和右侧预览。
  侧边栏开合时画面在预览位和全屏之间按 200 ms 过渡（`updatePreviewBounds(animate = true)`）：
  逐帧改的是画面容器和遮罩的布局，SurfaceView 的 Surface 对象不变，ExoPlayer 不会因此重配解码器。
  Android 7 以前 SurfaceView 的窗口位置异步更新，逐帧改尺寸会看到画面边缘跟不上，那些设备上仍然一步到位。
- `ChannelDrawer.kt`：播放页左侧半透明选台侧边栏，确定键/菜单键呼出，左右键切换分组（央视 / 卫视 / 国际 / 设置），
  展开后常驻，按确定/返回/菜单键、点右侧区域或**在面板上横向左滑**收起（拖过面板宽度四分之一或甩得够快，
  纵向为主的拖动仍然归滚轮）。面板左滑跟手用**屏幕坐标**（`rawX`）算位移：面板自己会跟着手指横向移动，
  相对面板的 `ev.x` 每帧都被自己的位移抵消一部分，拿它算会把手势算两遍，面板原地来回抖。
  面板从左侧滑入滑出（200 ms），不整层淡入淡出。
  **左滑收起时画面跟着一起长大**：面板报拖动进度（`onDragProgress`），播放页按比例把右侧画面从预览位
  连续插值到全屏；松手收起就从当前位置接着长满，没到收起线则退回预览位（`onDragCanceled`）。
  面板滑出、画面放大缩回、浮层停靠归位都用同一条 **200 ms**（`OPEN_CLOSE_MS` / `PREVIEW_MORPH_MS` /
  `DOCK_MORPH_MS`），松手退回时面板稍快（`SNAP_BACK_MS` 150 ms），画面和浮层仍按 200 ms 回预览位；
  滚轮松手对格位的 `SLIDE_MS` 也是 150 ms，和这套编排无关。
  **顶部频道名和底部节目块同时「归位」**：停靠时它们在 `leftMargin = panelWidth` 的紧凑档（小一号字、无羽化遮罩），
  收起时按同一个进度插值回全屏位（左移、字号内边距长回原样、遮罩淡回来），和画面一起落位；
  `ProgramOverlay` 用 `setDockDragProgress` 跟手、`cancelDockDrag` 退回停靠位，
  非拖动路径（按返回、点右侧画面、电视上按确定）则走 `setDocked(false)` 里那条 200 ms 的补间，
  落位后再停 1 秒就淡出（`HOME_LINGER_MS`），不再一到全屏就消失，也不赖在画面上。
  换台/启动时的浮层仍是 `DEFAULT_DURATION_MS`（4.5 秒）。设置里开了「时间显示 · 显示」时，
  这几处淡出只淡文字条和遮罩，右上角的时钟留下（见下面「设置页」）。
  最后一页是 `SettingsPanel`。
  滚轮每 15 秒推进正在播的进度；长频道名在音浪前省略；上下边缘的过渡槽位按露出比例淡出，静止时不露残字。
  **手机和电视的滚轮含义不同**：电视上遥控器没有「点一下」，居中那一项就是选中项，上下键/拖动滚动即换台；
  手机上滚轮只是浏览，滚动不换台，点哪一行才换到哪个台，红字和音浪始终标在正在播的那个台上
  （`selectOnTap`）。手机上点选之后**侧边栏不收起**，可以接着挑，回全屏点右侧画面、在面板上左滑或按返回；
  电视点选（确定键）照旧收起。切分组同理：电视会顺手切到该组居中的第一个频道，手机只翻页。
- `SettingsPanel.kt`：设置页的分组列表和交互。每组一行三项横排，画质格的主名字下面跟一行小号分辨率；面板窄时整页统一缩一档字号。详见下面「设置页」。
- `PlayingBarsView.kt`：频道滚轮用的红色音浪。
- `UiExt.kt`：通用的 `dp()` 换算、`isTv()` 和沉浸式隐藏系统栏工具。
- `player/NativePlayer.kt`：ExoPlayer 播放，换台复用同一个实例只换流；看门狗、解码器出错换人、解码偏好、画面缩放方式、视频比例回调和音频焦点都在这里。
- `player/VendorCodecSelector.kt`：解码器清单的排序，以及「出过事就换人」的记录。详见下面「看门狗和解码器」。
- `player/AudioCapability.kt`：判断某一档的音轨放不放得出来。
- `ckey/`：cKey 生成与身份处理（`CKey.kt` / `BssIdentity.kt` / `IdentityContext.kt` / `IdentityPm.kt`）。详见下面「身份」。
- `com/qq/taf/jce/`：JCE 报文的编解码（`JceInputStream` / `JceOutputStream` / `JceStruct`）；
  `com/tencent/videolite/android/datamodel/cctvjce/`：节目单用到的报文结构。
- `com/tencent/qqlive/tvkplayer/vinfo/ckey/`：cKey 的 JNI 桥和 guard 的 Kotlin 实现（`CKeyFacade` / `CKeyGuard` / `GuardCodec` / `comm/`）。
  **这些类名和引擎侧一一对应，不能改名**，见 `app/proguard-rules.pro`。
- `tools/`：不进安装包的脚本。`icons/build.py` 生成图标和横幅，`libstdcxx-stub/` 是 libstdc++ 桩的源码和编译脚本，
  `kotlin-warnings/lspdiag.py` 列出 Kotlin 插件「问题」面板里的警告。
- `app/src/test/`：电脑上跑的单元测试，不进安装包。

## 播放链路

1. `CKey.ensureReady()` 初始化 cKey 引擎（`GenCKey`，在 `.so` 里），后台取流线程上调用。
   主线程只提前调 `CKey.prepare()` 记下身份上下文，不加载 `.so`；设备指纹注册（`registerEstAsync`）要联网，放后台线程，不挡启动；
2. `YspClient.resolve()` 拿服务器时间（最近 10 分钟对过就直接外推，不重复请求）→ 生成 cKey → 请求 liveinfo
   → 拿到一条 `_dlna.m3u8`（普通 TS）；
3. ExoPlayer 直接解，直接出画。

页面每次起播之前先看 `CKey.unavailableReason()`：引擎彻底起不来（`.so` 加载失败、初始化出错）时重试多少次都一样，
不白试，直接把话说明白（「节目看不了：这台设备上的播放组件没加载起来」）。

页面是导出的，别的应用可以带三个 extras 把它拉起来（应用已经在运行时直接换台）：`pid`、`name`、`defn`。
**这三个值都来自外部**：`pid` 必须在频道清单里，`defn` 只认 `[a-z0-9_]{1,16}`，`name` 截到 20 个字，其余一律回落到默认值。

网页方案（WebView + `assets/player.js` + 央视频播放页）**已整体删除**，不要再捡回来：

- 网页链路的分片在 TS 层加了扰，要靠页面自带的 WASM 还原，页面还强制要求 WASM（`isWasmSupported()` 为假直接报 `100_wasm`）。
  塞给 ExoPlayer 必然绿屏，所以「隐藏 WebView 解析地址 + ExoPlayer」的混合方案不成立。
- 网页端慢在多付了三件事的时间：WASM 解码 + MSE 管道重建 + JS 播放器重启。

**换台是无缝的**：上一路一直放到新流首帧出来才让位。超过 1.2 秒还没出画面，底部居中的卡片换成常驻的
「正在打开 某某频道…」，免得以为按键没反应。
**只有真正出过画面的频道和画质才被记住**：换到一个放不出来的台就退出，下次不该还停在那里。

**换台实测（模拟器，release 构建）：按键到新画面 188 ~ 1000 ms。**
同一台设备 1080P 均值 434 ms、720P 均值 836 ms（各 8 次）：画质档位对耗时没有明显影响，
差的是 **CDN 首片什么时候到**，不是代码慢也不是分辨率（拆时间轴：cKey 22 ms + liveinfo 40 ms，剩下的全在等第一个分片）。

## 出错恢复

- **起播失败、中途断流**：先立刻重载两次，之后隔 15 秒、30 秒、60 秒再试，再往后每分钟一次。一直试，不放弃：
  老盒子常常是开机之后网络才连上，让它自己恢复比让老人去按遥控器强。上次恢复之后稳定播放超过 30 秒再出问题，重新从第一次数起。
- **网络一恢复就重连**（`registerDefaultNetworkCallback`，Android 7 起），不用干等退避计时；离上一次重连不到 3 秒的不跟。
- **退到后台就停流**：不占网络、不刷新 m3u8，解码器和缓冲都放掉。回到前台重新起播；
  停了超过 5 秒再放时直接跳到直播的最新位置，不然放完旧缓存会掉到直播窗口外面再断一次。
- **声音焦点交给 ExoPlayer**：别的应用出声时自动让路，画面停在最后一帧，底部居中提示「画面暂停了，按任意键继续」，
  按任意键或点一下屏幕就接着放。

## 看门狗和解码器

两个看门狗，超时都是 15 秒（正常起播 0.2 ~ 1.3 秒，留这么宽是为了不把慢网络上的正常起播误判成断流）：

- **缓冲看门狗**：进了缓冲 15 秒还没恢复，当断流。分片一直不回来这种卡法，ExoPlayer 自己是不报错的。
- **首帧看门狗**：地址交给播放器 15 秒还没出画面，当这路流有问题。暂停期间不计时。

`VendorCodecSelector` 给 ExoPlayer 的解码器清单排序：**没出过事的硬解 → 软解 → 这次运行里出过事的 → 已知有问题的硬解**。
厂商解码器按已知稳定性排名（`KNOWN_CODEC_RANKS`）；落到 `omx.google.h264.decoder` 这类软解会明显卡，所以能用的硬解排在前面。

设置页的「解码方式」是给用户和排查用的：`AUTO`（默认，完整排序和换人）、`HARDWARE`、`SOFTWARE`。
严格档位只在该类解码器里选，设备上一个这类都没有时才退回全部候选；不会在硬解全挂后偷偷切到软解，
因为用户明确选了只用哪一类。档位按设备记住，切换后重播当前频道让新清单生效，排序缓存按档位区分。
有单元测试（`VendorCodecSelectorTest`）。

ExoPlayer 自带的回退（`setEnableDecoderFallback`）只管**初始化失败**。老盒子上更常见的是另外两种：
初始化成功、跑起来才报错；初始化成功却不出帧（ExoPlayer 照样报「就绪」，只有声音，界面一直停在「正在打开…」）。
这两种由 `NativePlayer` 发现后自己处理，不上报给页面：把出事的解码器记下来挪到最后，
**`player.stop()` 之后用同一个地址重来**，用户只觉得这次起播慢了一点。

- **重来之前必须先 `stop()`**：直接换节目的话，ExoPlayer 会把原来的解码器留着接着用（media3 1.3.1 实测），换了顺序也轮不到下一个。
- 触发点有两个：播放器报错，异常链里带着 `MediaCodecDecoderException`；首帧看门狗到点时播放器是「就绪」状态、视频解码器已经建好。
- 初始化失败不算「出过事」：ExoPlayer 自己会顺着清单往下试；资源紧张时的一时失败，不该让一个解码器在这次运行里一直被弃用。
- 出过事的记录放在进程里（`VendorCodecSelector` 的伴生对象）：播放器会跟着页面重建，记录不能跟着丢。下次冷启动重新给它机会。
- 能试的都试过了就不自己重来，交给页面按一般的出错处理，免得在几个都不行的解码器之间绕圈：
  再排一遍清单还是老样子，或者排到最前面的那个也出过事，都算试过了。
- 全都出过事之后，重连时轮着来：最早出事的排到最前面（隔得最久，最可能是偶发的），谁都不会被另一个一直挡着。
- 日志：清单排好时 `YspCodec` 打一行 `codec discovery`，视频解码器建好时 `YspNative` 打一行
  `video decoder <名字> initialised`。真机上排查解码问题先看这两行。

排序和换人的规则有单元测试（`VendorCodecSelectorTest`）。两条触发路径在模拟器上都验过
（API 37 手机镜像的硬解跑起来报错；API 34 电视镜像上把看门狗超时临时改短，验「就绪却不出帧」那条）。
**真机上的老盒子还没验过。**

## 身份：这条链路的唯一门槛

`liveinfo` 返回 `iretcode=0` 和一条 `playurl` **不代表能播**，CDN 会校验 cKey 里的身份，对不上直接 403。

**cKey 的长度就是身份指纹：682 放行；586 / 618 / 660 / 671 / 607 都是 403。**
`YspClient.resolve()` 发现长度不是 682 会告警（`cKey length=…`），排查身份问题先看这一行。

cKey 引擎会用到的身份有几处：Context 包名、Application 类名、`/proc/self/cmdline` 进程名、
`classes.dex`、`AndroidManifest.xml`、`META-INF/*.RSA`。下面四处的值必须和服务方登记的一致：

1. `IdentityContext`：`getPackageName()` / `getApplicationInfo()` 返回服务方登记的包名 `com.cctv.yangshipin.app.androidp`；
2. `IdentityPm`：让 `getPackageInfo(登记包名)` 能查到。**必须有**，否则引擎调 `getPackageInfo` 抛 `NameNotFoundException`，
   JNI 层带 pending exception 继续跑，ART 直接 `SIGABRT` 掉整个进程。它和 `comm/` 下被引擎调到的那几个类一样，
   **任何接口都不能往外抛异常**，出错一律回默认值；
3. `BssIdentity`：用 `sun.misc.Unsafe` 改引擎数据区里 8 个身份字段（arm64 和 armv7 各一套偏移）。
   只在初始化之后、每次生成 cKey 之前各对一遍，都对的时候只读不写：实测引擎初始化完之后就不再动这些位置，
   所以没有起线程一直盯着改；
4. `AndroidManifest.xml` 里的 `android:process="com.cctv.yangshipin.app.androidp"`：让 `/proc/self/cmdline` 带上登记的进程名。

cKey 里的 guard 是纯 Kotlin 算的（`GuardCodec`）：引擎里那条路要校验 APK 签名，用不上。
guard 和 cKey 用同一个服务器时间：老盒子开机后系统时间常常是错的，拿本地时间算出来的 guard 会被当成过期的。

**R8 会改掉身份**：引擎会读 `classes.dex`，R8 改掉类名会让 cKey 从 682 掉到 607 → CDN 403 → 起不来。
所以 `app/proguard-rules.pro` 里 `-keep class com.zentv.app.** { *; }` 是**必须的**。
实测加新类（多一个 Kotlin 文件）长度仍是 682，说明它读的是类名而不是类数量或顺序，日常加代码不受影响。

**`libstdc++.so`**：新系统不再自带，`libckeygenerator.so` 会加载失败。
包里带了一个桩 `app/src/main/jniLibs/<abi>/libstdcxxstub.so`，它的 soname 就是 `libstdc++.so`。
`CKey.loadCKeyGenerator()` 先直接 `System.loadLibrary("ckeygenerator")` 走系统自带的 `libstdc++.so`，
只有加载报 `UnsatisfiedLinkError` 时才加载 `stdcxxstub` 兜底重试。
**不能先于引擎加载空桩**：Android 6 及以前只有一个全局链接器命名空间，先加载空桩会顶掉系统的 `/system/lib/libstdc++.so`，
导致进程内后续加载的厂商解码库（如小米电视 4 上的 Amlogic `libOmxCore.so`）调到空桩里的 `operator new` 直接 `SIGSEGV`。
桩的函数体是空的：`libckeygenerator.so` 和 `libckguard.so` 不从这个库导入任何符号，正常情况下永远调不到。
源码和编译脚本在 `tools/libstdcxx-stub/`，改了 `stub.cpp` 才需要重新生成。

**`.so` 必须解压安装**（`useLegacyPackaging = true`）：`BssIdentity` 是按文件名在 `/proc/self/maps` 里找 `libckeygenerator.so` 的加载基址的，
直接从 APK 里映射的话 maps 里只有 `base.apk`，找不到基址，身份字段就改不上。
minSdk 21 时 AGP 默认就是这么打的，`build.gradle.kts` 里写明了，是免得以后调 minSdk 把它带走。

**cleartext**：CDN 那边是 HTTP，`targetSdk 37` 默认禁明文，靠 `res/xml/network_security_config.xml` 放行
`ysp.cctv.cn` / `yangshipin.cn`。

正式包名为 `com.zentv.app`，应用名为 `ZenTV`。**包名不影响 cKey 身份**，那几处身份字段是固定值。

## 设置页

选台侧边栏最后一页是「设置」，按「画质 / 解码方式 / 画面比例 / 时间显示」分组，底部固定显示 `ZenTV <版本号>`。

- **上下左右键在选项格里移动**：上下换行时尽量保持列号，左右只在同一行里走，到行头/行尾就停住，
  不循环、也不切分组；离开设置页走返回、菜单或第二下确定。分组标题不在选项格里，上下键自然跳过。
  最上面一行是顶部的「设置」标签（见下面「光标默认在标签上」）；光标在选项格里时左右键到不了别的标签，
  要用左右键切分组，得先把光标挪回标签。
- **确定键分两下**：第一下让光标停着的选项生效并保存，设置页留着，方便接着调下一项；
  再按一下同一个选项（它已经是生效中的那个）才收起侧边栏、回到全屏播放。
  光标还停在「设置」标签上时按确定不算这两下，它只是进选项格，和按往下一样。
  画质原来跟着光标即时切换，但设置页有四个分组，从画质往下走到解码方式会经过其他画质档位，
  半路把画质改掉很难察觉；统一改成确认后生效。滚轮换台仍然保持光标即切。
- 生效中的选项和光标停着的选项都是红字，光标那格再加粗，画质下面那行分辨率也跟着红。
- **短底杠只标光标**：光标停着的那一格，主名字下面有一条红色短底杠，生效中的选项没有。
  只差粗细的话，电视上离远了分不清「在用」和「要选」。这条杠和频道分组标签下的是同一条
  （`ChannelDrawer.cursorBar`，14×2dp），尺寸和颜色只在那里定一次；
  画质的杠在主名字和分辨率之间，没有光标的格子也留着位置，光标挪动时行不跳。
- **光标默认在标签上**：刚进设置页，光标停在顶部的「设置」标签上：「设置」和其他选中的分组一样是红字加粗，
  杠在标签下面，选项格里只有生效中的红字。按往下才进选项格，回到上次停着的那一格（第一次是生效中的画质）；
  第一行再往上回到标签。光标进了选项格，「设置」还是红字加粗，杠挪到选项下面：整页始终只有光标那一处有底杠。
  **光标在标签上时左右键切分组**，和频道页一样成环：左到「国际」，右绕回「央视」。
  标签归 `ChannelDrawer` 管，杠跟着光标挪是 `SettingsPanel` 通过 `onTabCursor` 回调告诉它的。
  设置页不放频道滚轮那种音浪，少一个一直在动的东西。
- 每组一行三项横排，画质格把「高清 540P」拆成主名字和下面一行小号分辨率，
  没有分辨率的格用不可见的空行占位，三列主名字才对得齐。面板窄（小屏手机横屏）时整页统一缩一档字号，
  不逐项变化。
- 选中格被挡住时自动滚到视口中间。
- 版本号用页面自己的 Context 读，不能用 cKey 的 `IdentityContext`（它会把包名报成服务方的）。
- 画质分组只摆设备放得出来的档位（`AudioCapability.isPlayable`）；没有可选画质时显示「暂时没有可选的画质」。
- **「时间显示」只有「关闭 / 显示」两项**：选「显示」后浮层收起时只把顶部文字条、底部节目块和羽化遮罩淡掉，
  右上角那个时钟留在原地，每分钟按服务器时间走一格。**时钟还是浮层自己那一个视图**
  （`ProgramOverlay.clockView`，字号、阴影、停靠时缩小挪位都走原来的规则），
  不要另画一个常驻时钟：两只钟会挤在同一个角上，浮层收放时还会跳一下。
  退后台、停靠位放不下（`hide(immediate = true)`）时整层收掉，时钟也一起，不留后台计时。

## 画质

服务端在 liveinfo 的 `formats` 里下发该频道能用的画质，每条一路流：`fn`（取流参数 `defn` 的取值）、
`fnname`（界面显示名，服务端下发的那句话）、流 id、`acode`（音轨编码，16 是 AVS Audio Vivid 3A）。
画质列表直接用这份清单，不要写死。默认取 `fhd`（1080P），
老设备嫌吃力可以在设置页的画质分组降到 720P 或 540P。画质选项按确定键生效，不跟光标即时切换。

选过的档位按设备记住。**要的那一档服务端真给了、并且真放出了画面，才记住它。**
另外有两道保护，为的是不掉进「一直撞在同一个坏档位上」：

- **换画质没出画面就出错**（这一档取不到，或者这台设备放不出来）：退回原来的档位重新起播，
  底部居中说明「这个画质暂时看不了，已切回原来的画质」。这不算频道的故障，不计入重试退避。
  换画质还没出画面时点回原来那一档，算是反悔，也直接回去。
- **服务端实际给的档位这台设备放不出来**（比如 AVS Audio Vivid 3A）：退到默认档重取一次，只退一次，免得服务端一直回同一档时来回打转。

- **`defn` 只能取 `formats` 里给的值。** 服务端对不认识的 `defn` 不报错，直接回退，写死的清单拿不到 `sfhd`。
- **`spacode=23` 是承重的**，改了 `formats` 里的档位就变了。
- 杜比音效那一档（`sfhd`，`acode=16`，音轨是 AVS Audio Vivid 3A，
  TS 里是私有流 `stream_type=0xD5`）**ExoPlayer 解不了**：TS 解析器不认私有流，
  取流后根本没有音频轨，只有画面。所以画质列表里不摆这一档，见 `player/AudioCapability.kt`。

## 画面比例

设置页的第三组，按设备记住（`aspect_mode`），即时生效，不重新取流。默认「适应屏幕」。

- **适应屏幕（`FIT`）**：保持视频原始比例，屏幕比例对不上时居中留黑边。长屏手机左右留黑边，
  4:3 电视上下留黑边。实现上把画面容器缩到按视频比例算出的矩形（`PlayerActivity.computeVideoRect`），
  SurfaceView 跟着容器走；解码器仍然拉满 Surface，因为 Surface 本身已经是视频比例。
- **拉伸铺满（`STRETCH`）**：画面容器占满整屏，解码器用 `SCALE_TO_FIT` 拉满，比例会变形。
- **裁剪铺满（`CROP`）**：画面容器占满整屏，解码器用 `SCALE_TO_FIT_WITH_CROPPING` 保持比例铺满并裁掉溢出部分。

缩放方式通过 `Renderer.MSG_SET_SCALING_MODE` 发给视频渲染器（只对 SurfaceView 有效）。
首帧出来、换台换分辨率时 `NativePlayer` 回调 `onVideoAspectChanged`，页面按新比例重排一次。
布局计算有单元测试（`SnapshotAndLayoutTest`）。侧边栏展开时的右侧缩小预览始终按原始比例，不受这个设置影响。

## 节目单

节目单走央视频的 JCE 接口（`jacc.ysp.cctv.cn`，cmdId 25801 `TVProgramRecentList`）：
**一次请求覆盖全部频道**，每个频道给正在播出和后面两档，带开始时间和时长。
选台侧边栏里，频道名下面加一行「正在播：节目名」，正在看的那个频道再多一行「下一档 12:00 节目名」。

- 报文是 TAF/JCE 二进制，外面套一层信封：信封 = `0x13` 头 + gzip(`0x26` 框(JCE 报文)) + `0x03` 尾。
  编解码在 `com/qq/taf/jce/`，报文结构在 `com/tencent/videolite/android/datamodel/cctvjce/`，
  两个包都是 Kotlin 写的：每个字段一个 tag，写的时候按 tag 排，读的时候按 tag 找。
- **报文来自网络，按不可信的数据对待**：长度、嵌套层数、剩余字节数都对得上才往下读，对不上抛 `JceDecodeException`，
  不照着报文里报的长度去分配内存。编解码有回归测试（`JceCodecTest`）。
- **`head.appId` 必须是 `1200013`**（业务 app id）。写错的话网关一律回 404 `trpc-ret: 1002`，
  跟报文内容无关，很容易误判成「协议不对」。信封里那个 app id（1001048）填什么都收。
- 信封里的长度字段写的是**压缩前**的长度，写成压缩后的，服务端会当成报文损坏直接拒收。
- 不用登录：token 传空数组，guid 随便一个 32 位字符串都行，机器自己生成一个存着就够了。
- **刷新节奏跟着服务端**：`intervalSec`（现在是 180 秒）就是缓存有效期（夹在 60 ~ 1800 秒之间）。
  只在打开选台侧边栏、回到前台时看一眼要不要重取，不做定时轮询。冷启动时等首帧出来再取，不跟第一路流抢网络。
  取不到不动旧数据，隔 30 秒再试。
- **单日兜底缓存会跨日清理**：临近午夜拉到的次日节目单只留今天和兜底目标日（18 点后是明天，否则是今天）的条目，
  长期不关机的盒子不会越积越多；主节目单和单日节目单各用一条可超时的 daemon 线程，不拦进程退出。
- 「现在」用的是**服务器时间**（取流时对时的结果，没对过时用本地时间），老盒子开机时系统时间常常是错的。
  节目单和实际播出常有几分钟出入：没有正好落在区间里的，取 10 分钟内刚结束的那档当正在播；
  结束得更久的不算，那是这份节目单已经过期了。
- **半夜要补「跨日还在播」的那档**：接口按「当天」下发，午夜前开播、现在还在播的节目两边都查不到
  （主列表从下一档开始给，前一天的全天节目单又被截在 00:00）。所以主列表的第一档还没开始时，
  按需去前一天的全天节目单取最后一档，标题用它、时长补到当天第一档开始（`ProgramGuide.carryProgram`），
  按频道缓存到下一档开始为止，一天只在半夜这一小段里各发一次请求。
  补之前要求前一天最后一档确实播到了午夜：半夜停播的台不硬拼。
  没有这段兜底的话，这些台在 00:00 到下一档开始之间没有「正在播」，节目名、时间、进度条和缩略图会一起空掉。
- **缩略图地址是按频道的**：服务端给的是该频道的实时截图，同一个频道每档节目都是同一个地址
  （`livescreecshot.ysp.cctv.cn`）。所以「现在这档」缺失时照样用列表里任意一条的地址（`ProgramGuide.snapshotUrl`），
  不要只在 `current != null` 时才绑图。
- 节目名挤在一行里（相对字号 0.58），视图数量不变，还是每个频道一个 TextView。

节目单**不在换台的关键路径上**：取不到、过期、时间对不上，都不影响播放。

JCE 那套代码不靠反射：报文结构都是直接 new 出来填字段，所以 R8 改名、裁剪都不影响解析，
`app/proguard-rules.pro` 里不用给它留规则。

## 手机和电视：都横屏

`PlayerActivity` 在清单里固定了 `sensorLandscape`：手机和电视打开都是横屏，手机竖着拿也横着显示，不做竖屏布局。

- 用 `sensorLandscape` 不用 `landscape`：跟着传感器走左右两个横屏方向。系统里锁了竖屏的设备照样横屏
  （四种锁定值在 Android 17 模拟器上都试过）。电视盒子本来就只有横屏，不受影响。
- `configChanges` 接住转向：页面不重建，流不重载。尺寸变化（转向、分屏、折叠屏展开、投屏分辨率切换）时
  根布局监听会重算侧边栏宽度、右侧缩小预览和停靠浮层，不用等下一次打开侧边栏。
- Android 16 起，大屏（平板、折叠屏展开）会无视这条限制，跟着设备转。
- 屏幕不是 16:9 时（长屏手机、4:3 电视），画面怎么铺由设置页的「画面比例」决定，默认适应屏幕、留黑边不变形。
- 手机上的操作：**左半屏上下滑调亮度、右半屏上下滑调音量**，居中显示一条指示（名字 + 数值 + 红色进度），
  停手约 0.9 秒淡出；轻点屏幕呼出选台侧边栏；连按两次返回退出。**上下滑不再换台**，换台从侧边栏里选：
  滚轮滚动只是浏览，点一下哪一行才换到哪个台（电视上仍然是滚动即换台），点完侧边栏留着接着挑，
  回全屏点右侧画面、左滑或按返回。
- 亮度改的是本应用窗口（`screenBrightness`），不写系统设置，退出应用恢复系统亮度；最低留 5%，
  免得太暗连指示条都看不见。音量直接调系统媒体流，会一直保留。
- 手机第一次出画时在画面中间显示 5 秒操作提示（「轻点选台 · 左半屏上下滑调亮度 · 右半屏上下滑调音量」），
  只显示一次，标记存在 `ysp_prefs` 的 `touch_guide_shown` 里；电视不显示。一碰屏幕就提前收起。
- 手机上的分组标签上下内边距加到 12dp（连同文字约 48dp），电视用遥控器，保持原来的 4dp 紧凑高度。
- 小屏（1280×720 / 320dpi，横屏 640×360dp）上验过：侧边栏 227dp、行高自动缩到 66dp、设置页三列缩到 14sp，
  操作提示、亮度/音量指示条都放得下，不用单独加宽面板或改成全宽列表。更窄的屏幕先截图再看。
- 滑动第一步先判主方向：纵向位移要是横向的 1.5 倍以上才算调亮度/音量，横着划屏幕不会顺手改数值；
  多指按下整次手势忽略。侧边栏打开时手势完全被面板挡住，不会同时调数值。
- 侧边栏里的条目**点一下就选**。系统的默认做法是「点一下还没聚焦的条目只拿焦点、不算点击」，得点第二次；
  频道行建成 `isFocusable = false`（`ChannelDrawer.createChannelRow`），不参与焦点，抬手就照常算点击。
- **挖孔/刘海避让**：横屏时手机的挖孔可能正压在贴左边缘的侧边栏上。`drawerHost` 收 `displayCutout` 的
  安全区（`safeInsetLeft/Top/Bottom`），交给 `ChannelDrawer.setCutoutInsets()` 加进面板内边距，
  频道名可用宽度跟着减。**面板宽度不变**：右侧缩小预览和停靠的节目浮层都按 `panelWidth` 从屏幕边缘定位，
  面板本身挪了它们就对不上。画面仍然铺满整屏，不避让。电视没有挖孔，安全区是 0，行为不变。
- Android 12 起的系统启动图（`values-v31/themes.xml`）底色指定成黑的，不然手机上启动时会白闪一下。

## 图标和电视横幅

位图都是 `tools/icons/build.py` 从 `design/zentv-logo.png`（黑底上抠出来的柔和渐变立体 `ZenTV` 字标，带透明通道）生成的，**不要手改 `res` 下的位图**。
保留母版本身的柔和渐变立体色，单色层（主题图标）单独输出纯白 alpha 形状。
在 `nix develop .#icons` 里跑（要 Pillow 和 numpy）：

```bash
python3 tools/icons/build.py                 # 生成 app/src/main/res 下的全部位图
python3 tools/icons/build.py --preview       # 另出一张预览 build/icons-preview.png
python3 tools/icons/build.py --store         # 另出应用商店要的两张图到 design/store/
python3 tools/icons/build.py --png           # 位图存成 PNG（体积大三倍多，一般用不着）
python3 tools/icons/build.py --extract 原图.jpg   # 换图时才用：黑底 JPG → design/zentv-logo.png
```

- 自适应图标（Android 8.0 起，手机和电视都用它）：`mipmap-anydpi-v26/ic_launcher.xml` = 黑色背景层 + `ZenTV` 字标前景层 + 单色层
  （Android 13 起的主题图标）。前景层和单色层以单份 `432×432` 无损 WebP 放进 `drawable-nodpi/`，避免 `xhdpi`/`hdpi` 电视桌面或 Android 12+ 160dp 启动图先按低密度解码再拉大发糊；字标占露出宽度的 64%（四个角落在直径 66dp 的安全圆里），什么形状都裁不到。
- 旧版图标（Android 7.1 及以前，以及不走自适应图标的电视桌面）：`mipmap-nodpi/ic_launcher.webp`（`256×256` 无损 WebP），黑色方圆底板铺满画布（不留透明外边，跟电视桌面其他图标同宽）+ 居中 `ZenTV` 字标。避免老电视桌面（如小米电视 4 的 `xhdpi`）把 96×96 小图放大到 ~180px 拉糊。没有 `roundIcon`，它只在一两个启动器上用，8.0 起被自适应图标取代了。
- 电视横幅（`android:banner`）是位图，160×90dp（xhdpi、xxxhdpi 各一张），纯黑底板居中放 `ZenTV` 字标（占宽 75%，自带应用名，左右各留 20dp 安全边），不是自适应图标。
- 位图都是无损 WebP（不做 4:2:0 色度抽样，细笔画和边缘不发虚），5 张共约 65 KB。
- Pixel 启动器不给不在它名单里的应用上主题图标，带单色层的第三方应用都一样；单色层本身用平台接口验过是好的。

## 目标设备与约束

这些约束决定技术选型，改动前先确认没有破坏它们：

- **老旧设备**：Android TV 盒子、低端手机。CPU、内存、存储都紧张，不能按现代旗舰机标准做假设。
- **性能与占用优先**：常驻内存、启动时间、安装包体积、后台耗电都是功能的一部分。
- **老人使用**：遥控器是主要输入，文字要大，焦点要清楚，误触要可恢复。不要假设用户能看懂技术术语或复杂设置。

## 还没做

- 正式发布密钥托管（Gradle 侧已支持 `keystore.properties` 与 `ZENTV_KEYSTORE_*` 环境变量，正式发版前生成并妥善备份长期 keystore 即可）。
- 真机验证：解码器排名表和解码器出错换人都只在模拟器上验过，老盒子的真机上可能落到软解。
- 画面比例的真机验证：只在电视模拟器上用 `wm size` 改成 4:3 逻辑分辨率验过适应 / 拉伸 / 裁剪，长屏手机和真实 4:3 电视还没上过手。
- 针对特定频道画质档位的逐个核验。
- 节目单只做了「正在播出 + 下一档」。整天的节目单、回看（那些「已过期/可回看」的状态是回看功能的）都没做，也没必要做。
- 换台还能再快一点：现在每次换台是「一次 liveinfo + 一次 m3u8」。可以预取下一路的 m3u8（DNS + TLS 预热）省掉握手和首包 RTT。
- 依赖没升：media3 还在 1.3.1，lint 会提醒有新版本。升级要重新确认挂着 `UnstableApi` 的那几处接口
  （解码器清单、分析监听、音频焦点），以及「换节目时解码器被留着」的行为还在不在，得单独做一轮验证。
- 协议失效的降级方案：这套做法依赖央视频的私有接口和 cKey 算法，对方改协议就会失效。
  降级方案（直接提示不可用；网页通道已经删掉，见「播放链路」）还没设计。
  做这个决定前，先确认符合上面的设备约束，并把结论补进这个文件。
