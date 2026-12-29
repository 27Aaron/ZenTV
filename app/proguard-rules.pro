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
# 仅对 ckey 包保留全部成员，其余业务类保留类名同时允许 R8 内联/裁剪内部死方法与 Log.d。
-keep class com.zentv.app.**
-keep class com.zentv.app.ckey.** { *; }

# 将非 keep 的三方库（Media3/Guava/Kotlin 等）扁平化到默认包，缩减 DEX 字符串与包名表
-repackageclasses ''

# 配合 Release 的 -Xno-*-assertions，一并移除依赖库里的 Kotlin 非空断言桩
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNull(java.lang.Object);
    public static void checkNotNull(java.lang.Object, java.lang.String);
    public static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
    public static void checkParameterIsNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNullParameter(java.lang.Object, java.lang.String);
    public static void checkReturnedValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkReturnedValueIsNotNull(java.lang.Object, java.lang.String, java.lang.String);
    public static void checkFieldIsNotNull(java.lang.Object, java.lang.String);
    public static void checkFieldIsNotNull(java.lang.Object, java.lang.String, java.lang.String);
}

# 保留 Log.i/w/e 排查日志，仅剔除三方库与非 keep 代码里的 verbose/debug 日志
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
-assumenosideeffects class androidx.media3.common.util.Log {
    public static void d(...);
}

# 消除 HlsMediaSource.Factory.<init> 对 HlsExtractorFactory.DEFAULT 的死默认读取（紧接着被 setExtractorFactory 覆盖）
-assumenosideeffects class androidx.media3.exoplayer.hls.HlsExtractorFactory {
    public static final androidx.media3.exoplayer.hls.HlsExtractorFactory DEFAULT return null;
}
