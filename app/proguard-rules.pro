# cKey 的 JNI 桥：native 按类名+方法名查找符号，改名会导致 UnsatisfiedLinkError。
-keep class com.tencent.qqlive.tvkplayer.vinfo.ckey.** { *; }

# native 也会查找这些 comm 类（ChallengeUtil/AESUtil/VsUtils/VsReporter）。
-keep class com.tencent.qqlive.tvkplayer.vinfo.ckey.comm.** { *; }

# 被 native 调用的方法
-keepclasseswithmembernames class * {
    native <methods>;
}

# 保留我们自己的类名：libckeygenerator.so 生成 cKey 时会读 classes.dex 里的身份信息，
# R8 改掉类名会让 cKey 长度从 682 变成 607，服务端不认，CDN 对取到的 m3u8 直接 403。
-keep class com.yangshipin.player.** { *; }
