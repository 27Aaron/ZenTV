# 保留 @JavascriptInterface 标注的方法与注解，防止 Release 包 R8 混淆后网页 JS 无法回调原生层
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
