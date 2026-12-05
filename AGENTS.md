## 项目是什么

一个在 Android TV 上观看直播电视的应用，也能在安卓手机上使用。面向家里长辈：目标是让老旧设备跑得动，操作简单。

仓库已初始化 Android 工程，可构建出可安装的 APK，已在 TV 模拟器上验证选频道、换台和直播播放。

## 构建与运行

在仓库根目录执行。Gradle 用 Android Studio 自带的 JDK：

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"

./gradlew :app:assembleDebug     # 打包，产物在 app/build/outputs/apk/debug/
./gradlew :app:installDebug      # 装到已连接的设备（adb devices 可先确认）
```

Android Studio 直接打开仓库根目录即可同步；首次构建约 40 秒。

## 代码结构

- 单 module：`app/`。没有多模块拆分，也没有依赖注入框架。
- `Channel.kt`：频道数据结构和仓库，从 `assets/channels.json` 加载全部 51 个免费频道并记忆上次观看频道。
- `MainActivity.kt`：按「央视 / 卫视 / 国际」分组的频道列表（ScrollView + TextView）；首次启动自动进 `PlayerActivity` 续播上次频道，返回时自动聚焦到当前频道。
- `PlayerActivity.kt`：播放页壳子，负责沉浸式全屏、保持亮屏、黑色加载遮罩、右下角频道卡片、遥控器按键换台、防误按返回退出和失败重载调度。
- `ChannelDrawer.kt`：播放页左侧半透明选台侧边栏，确定键/菜单键呼出，支持左右切换分组（央视 / 卫视 / 国际）、8 秒自动收起。
- `YspWebPlayer.kt`：封装央视频官方播放页的 WebView（`https://www.yangshipin.cn/tv/home?pid=`）、桌面 UA、屏蔽网页焦点与触摸、注入 `assets/player.js`、`YspHost` 桥接回调以及销毁时彻底释放 WebView。
- `app/src/main/assets/player.js`：注入页面的独立 JS 脚本，负责 `<video>` 全屏固定、自动播放、冻结帧截屏、初始画质降档、原地换台以及播放中途断流看门狗（原地重拉 + 通知原生重载）。
- `UiExt.kt`：通用的 `dp()` 换算和沉浸式隐藏系统栏工具。
- 播放页内换台不整页刷新：直接替换站点 `TVA` 组件的 `videoConfig`（`{pid, vid}`，`vid` 就是频道的 `streamId`），播放器的 watcher 收到新值后原地换流。站点的 `TVA.changeTV()` 也走这条路，但会先做路由跳转和节目单请求，实测多等约 300ms，所以不用它；`videoConfig` 结构对不上时自动退回 `changeTV()`。换台瞬间把当前画面截成一张图盖住网页，等新流真正出画（`requestVideoFrameCallback`）再揭开。旧画面不中断，网页自己的海报和加载动画也被挡住。
- 首次进入频道时，站点在注入脚本之前就按默认 fhd（1080P）取流，改不了；出画后脚本再用站点的换档接口 `getLiveUrlsByVid(pid, vid, 'shd', 0)` 原地降到 shd（降档期间同样冻结画面），失败则退回 fhd。之后所有换台直接拉 shd。画质由 `PlayerActivity` 的 `EXTRA_DEFN` 控制，默认 shd（720P）。
- 换台实测（模拟器，shd）：按键到新画面约 1.1 到 1.9 秒，典型 1.5 秒左右；跳过路由跳转前是 1.9 到 2.2 秒。官方 App 约 0.4 秒。差距出在播放路线：网页端要等页面播放器取流、下载分片、解扰后再交给 MSE 起播，这一段本身就要 1 秒以上，不是实现能消掉的。
- 试过把 hls.js 的 `liveSyncDurationCount` 从默认 3 改成 1（起播更贴直播边缘），实测反而更慢：起播点落在分片尾部，播放器要等下一个分片才能出画。保持站点默认。
- 站点每次起播会先建一个播放器再销毁重建，控制台会看到 `manifestParsingError` 和 `a0b is not defined`。这是站点自身行为，和我们的注入无关，不影响播放，不用管。
- **视频必须由网页自己播放，不要再做「隐藏 WebView 解析地址 + ExoPlayer」的混合方案**：网页端只提供适配它自己播放器的流，分片经过处理，只有页面里的播放器能还原，换 ffmpeg / ExoPlayer 直接解码会绿屏花屏。官方 App 的播放通道需要厂商签名，网页端拿不到，仿造也脆弱且有合规风险，这条不做。
- 目前零第三方依赖（Media3 已随混合方案一起移除）。加依赖前先算 APK 体积和内存代价。
- 版本：AGP 9.5.3、Gradle 9.6.0、compileSdk / targetSdk 37、minSdk 21。AGP 9 内置 Kotlin 编译，不要再引入 `org.jetbrains.kotlin.android` 插件。
- 包名 `com.yangshipin.player` 是占位，发布前替换。

## 目标设备与约束

这些约束决定技术选型，改动前先确认没有破坏它们：

- **老旧设备**：Android TV 盒子、低端手机。CPU、内存、存储都紧张，不能按现代旗舰机标准做假设。
- **性能与占用优先**：常驻内存、启动时间、安装包体积、后台耗电都是功能的一部分。
- **老人使用**：遥控器是主要输入，文字要大，焦点要清楚，误触要可恢复。不要假设用户能看懂技术术语或复杂设置。

## 数据资料

`docs/央视频频道地址.md` 是从央视频电视首页采集的频道清单：

- 51 个免费频道：CCTV 21、CGTN 6、卫视 23、中国教育电视台 1。VIP 和限免频道不在收录范围。
- 每个频道有 `pid`（播放页参数 `?pid=`）和 `streamId`（拉流参数 `cnlid`）。
- 拉流请求字段：`livepid` 填 pid，`cnlid` 填 streamId，`defn` 选画质（`fhd` 1080P / `shd` 720P / `hd` 540P），首次加载 `adjust=1`，手动切换 `adjust=0`。
- 画质对照只在 CCTV1 上验证过，其他频道档位可能不同，接入前需逐个确认。
- 数据是 2026-12-03 的快照，pid 和 streamId 可能变动，写死前要评估失效后的降级方案。

## 还没做

频道墙 / 频道条 UI、频道数据从文档导入、断流自动重试（目前只有换台失败时整页重载、首次加载超时提示）、手机端适配、正式图标和包名。软件解码开关在 WebView 路线里做不了（解码器由网页和系统决定）；如果以后老盒子硬解花屏严重，再评估是否值得为它换回原生播放路线。做这些决定前，先确认它们符合上面的设备约束，并把结论补进这个文件。
