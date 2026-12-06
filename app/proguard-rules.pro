# cKey 的 JNI 桥：引擎按「类名 + 方法名」找符号（Java_com_tencent_qqlive_tvkplayer_vinfo_ckey_…）。
# 同一个包下的 comm 类（ChallengeUtil / AESUtil / VsUtils / VsReporter）也是按类名 + 方法名找的。
# 改名会导致 UnsatisfiedLinkError，整个包原样保留。
-keep class com.tencent.qqlive.tvkplayer.vinfo.ckey.** { *; }

# 被引擎调用的方法
-keepclasseswithmembernames class * {
    native <methods>;
}

# 保留我们自己的类名：libckeygenerator.so 生成 cKey 时会读 classes.dex 里的类名，
# R8 改掉类名会让 cKey 长度从 682 变成 607，服务端不认，CDN 对取到的 m3u8 直接 403。
# 下面这行写的是占位包名，发布前跟 app/build.gradle.kts 的 applicationId 一起换。
-keep class com.yangshipin.player.** { *; }
