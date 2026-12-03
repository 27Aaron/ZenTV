## 项目是什么

一个在 Android TV 上观看直播电视的应用，也能在安卓手机上使用。面向家里长辈：目标是让老旧设备跑得动，操作简单。

仓库已初始化 Android 工程，可构建出可安装的 APK。播放和网络请求还没做。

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
- `MainActivity.kt`：一个原生 View 的频道列表（ScrollView + TextView），遥控器焦点高亮，点击弹 Toast 显示 pid / streamId。频道数据暂时硬编码在这里。
- 目前零第三方依赖。加依赖前先算 APK 体积和内存代价。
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

播放（Media3）、拉流地址请求、频道数据从文档导入、手机端适配、正式图标和包名。做这些决定前，先确认它们符合上面的设备约束，并把结论补进这个文件。
