package com.yangshipin.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * 封装央视频网页播放器的 WebView。
 *
 * 职责边界：只管 WebView 配置、注入 assets/player.js、JS 桥接通信、
 * 页内换台调用以及安全销毁；不关心遮罩 UI、遥控器按键和频道列表。
 *
 * 为什么必须走网页播放：网页端只提供适配它自己播放器的流，分片经过处理，
 * 只有页面里的播放器能还原，换 ExoPlayer / ffmpeg 直接解码会绿屏花屏。
 */
class YspWebPlayer(
    context: Context,
    preferredDefn: String,
    listener: Listener,
) {

    interface Listener {
        fun onPlaying()
        fun onStalled(reason: String)
        fun onSwitchFailed()
        fun onStreamLost()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val defn: String = normalizeDefn(preferredDefn)
    private val playScript: String = loadScriptTemplate(context).replace("__YSP_DEFN__", defn)

    private var listener: Listener? = listener
    private var destroyed = false

    private val webView: WebView = createWebView(context)

    val view: View
        get() = webView

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createWebView(context: Context): WebView {
        return WebView(context).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            // 播放确认前保持不可见，避免启动瞬间网页内容盖到遮罩上面
            visibility = View.INVISIBLE

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                userAgentString = DESKTOP_UA
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }

            // 遥控器和触摸事件都不交给网页，避免焦点跑进页面内部控件
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            setOnTouchListener { _, _ -> true }

            addJavascriptInterface(
                Bridge(mainHandler) { if (destroyed) null else this@YspWebPlayer.listener },
                BRIDGE_NAME,
            )

            webViewClient = object : WebViewClient() {
                override fun onPageCommitVisible(view: WebView, url: String) {
                    // API 23+：页面开始显示前就把全屏样式注入进去；低版本会走 onPageFinished
                    injectPlayScript(view)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    Log.d(TAG, "page finished $url")
                    injectPlayScript(view)
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    Log.d(TAG, "console ${msg.message()}")
                    return true
                }
            }
        }
    }

    private fun injectPlayScript(view: WebView) {
        if (destroyed) return
        view.evaluateJavascript(playScript, null)
    }

    fun load(pid: String) {
        if (destroyed) return
        webView.loadUrl(pageUrl(pid))
    }

    /**
     * 页内换台：调用页面里的 __yspSwitch(pid) 直接改 TVA.videoConfig 换流，不刷新整页。
     * 如果网页结构变了或脚本未就绪，通过 [onFallback] 让调用方退回整页加载。
     */
    fun switchChannel(pid: String, onFallback: () -> Unit) {
        if (destroyed) return
        webView.evaluateJavascript(buildSwitchScript(pid)) { result ->
            if (destroyed) return@evaluateJavascript
            Log.d(TAG, "switch pid=$pid -> $result")
            if (result?.trim('"') != "ok") {
                onFallback()
            }
        }
    }

    fun pause() {
        if (destroyed) return
        webView.onPause()
        webView.pauseTimers()
    }

    fun resume() {
        if (destroyed) return
        webView.resumeTimers()
        webView.onResume()
    }

    /**
     * 老旧设备上 WebView 很容易持有 Activity 引用导致内存泄漏，
     * 销毁前先解绑桥接和父容器，再释放底层渲染资源。
     */
    fun destroy() {
        if (destroyed) return
        destroyed = true
        listener = null
        mainHandler.removeCallbacksAndMessages(null)

        webView.stopLoading()
        webView.removeJavascriptInterface(BRIDGE_NAME)
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = null
        webView.loadUrl("about:blank")
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.removeAllViews()
        webView.destroy()
    }

    private class Bridge(
        private val mainHandler: Handler,
        private val listenerProvider: () -> Listener?,
    ) {
        @JavascriptInterface
        fun onPlaying() {
            Log.d(TAG, "bridge onPlaying")
            mainHandler.post { listenerProvider()?.onPlaying() }
        }

        @JavascriptInterface
        fun onStalled(message: String) {
            Log.d(TAG, "bridge onStalled $message")
            mainHandler.post { listenerProvider()?.onStalled(message) }
        }

        @JavascriptInterface
        fun onSwitchFailed() {
            Log.d(TAG, "bridge onSwitchFailed")
            mainHandler.post { listenerProvider()?.onSwitchFailed() }
        }

        @JavascriptInterface
        fun onStreamLost() {
            Log.d(TAG, "bridge onStreamLost")
            mainHandler.post { listenerProvider()?.onStreamLost() }
        }
    }

    companion object {
        const val DEFN_HD = "hd"
        const val DEFN_SHD = "shd"
        const val DEFN_FHD = "fhd"

        private const val TAG = "YspWeb"
        private const val BRIDGE_NAME = "YspHost"
        private const val SCRIPT_ASSET = "player.js"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        @Volatile
        private var cachedScript: String? = null

        fun normalizeDefn(value: String?): String = when (value) {
            DEFN_HD, DEFN_SHD, DEFN_FHD -> value
            else -> DEFN_SHD
        }

        private fun pageUrl(pid: String): String =
            "https://www.yangshipin.cn/tv/home?pid=$pid"

        private fun loadScriptTemplate(context: Context): String {
            cachedScript?.let { return it }
            val loaded = context.applicationContext.assets
                .open(SCRIPT_ASSET)
                .bufferedReader()
                .use { it.readText() }
            cachedScript = loaded
            return loaded
        }

        private fun buildSwitchScript(pid: String): String {
            val quotedPid = JSONObject.quote(pid)
            return """
                (function (pid) {
                  try {
                    if (typeof window.__yspSwitch !== 'function') return 'no-script';
                    return window.__yspSwitch(String(pid));
                  } catch (e) {
                    return 'err:' + e;
                  }
                })($quotedPid)
            """.trimIndent()
        }
    }
}
