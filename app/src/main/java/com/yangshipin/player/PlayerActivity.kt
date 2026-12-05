package com.yangshipin.player

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView

/**
 * 播放页：直接加载央视频官方播放页，由页面自己取流和播放，
 * 注入 CSS/JS 让 video 铺满全屏并自动播放。
 *
 * 为什么不用「隐藏 WebView 解析地址 + ExoPlayer 播放」：网页端只提供适配
 * 它自己播放器的流，分片经过处理，只有页面里的播放器能还原，ExoPlayer
 * 直接解码会绿屏花屏；官方 App 的播放通道需要厂商签名，网页端拿不到，
 * 也不适合仿造。
 *
 * 换台不刷新页面：直接把 TVA 组件的 videoConfig 换成目标频道，播放器
 * watcher 收到新 pid/vid 后只换流（changeTV 也走这条路，但会先做 router
 * replace 和节目单请求，白等约 300ms）。切换期间把旧画面冻结成一张图盖住
 * 网页，等新流真正出画再撤掉，观感和官方 App 一致。
 */
class PlayerActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var cover: FrameLayout
    private lateinit var status: TextView
    private lateinit var channelCard: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val hideCardRunnable = Runnable { channelCard.visibility = View.GONE }

    private val pid: String by lazy { intent.getStringExtra(EXTRA_PID) ?: "" }
    private val channelName: String by lazy { intent.getStringExtra(EXTRA_NAME) ?: "" }

    private var channelIndex = -1
    private var isPlaying = false

    /**
     * 网页播放器默认拉 fhd（1080P，单个分片约 2.5MB），老设备上首片下载和软解都吃力。
     * 默认降到 shd（720P）：换台更快、解码压力减半；频道没有 shd 时自动回落 fhd。
     */
    private val preferredDefn: String by lazy {
        val value = intent.getStringExtra(EXTRA_DEFN)
        if (value == "hd" || value == "shd" || value == "fhd") value else "shd"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        channelIndex = Channels.indexOfPid(pid)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            // 播放确认前不显示，避免启动瞬间网页内容盖到遮罩上面
            visibility = View.INVISIBLE
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                userAgentString = DESKTOP_UA
                cacheMode = WebSettings.LOAD_DEFAULT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                }
            }
            // 遥控器/触摸都不交给网页，避免焦点跑进页面内部控件
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            setOnTouchListener { _, _ -> true }

            addJavascriptInterface(Bridge(), "YspHost")
            webViewClient = object : WebViewClient() {
                override fun onPageCommitVisible(view: WebView, url: String) {
                    // 页面开始显示前就把全屏样式注入进去
                    view.evaluateJavascript(playScript(), null)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    Log.d(TAG, "page finished $url")
                    view.evaluateJavascript(playScript(), null)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    Log.d(TAG, "console ${msg.message()}")
                    return true
                }
            }
        }

        status = TextView(this).apply {
            setTextColor(Color.rgb(200, 200, 200))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            gravity = Gravity.CENTER
            text = loadingText(channelName)
        }
        cover = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            addView(
                status,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
        }

        channelCard = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(16), dp(28), dp(16))
            background = GradientDrawable().apply {
                setColor(0xCC000000.toInt())
                cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
        }

        root.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            cover,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            channelCard,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.BOTTOM,
            ).apply {
                rightMargin = dp(48)
                bottomMargin = dp(48)
            },
        )
        setContentView(root)

        webView.loadUrl(pageUrl(pid))
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val delta = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_DPAD_LEFT -> -1
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                else -> 0
            }
            if (delta != 0) {
                switchChannel(delta)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * 页内换台（JS 直接改 TVA.videoConfig），JS 负责冻结旧画面、等新流出画再揭开。
     * 网页结构变了或频道不在页面列表里时，退回整页加载。
     */
    private fun switchChannel(delta: Int) {
        if (!isPlaying || channelIndex < 0) return
        val size = Channels.ALL.size
        val next = (channelIndex + delta + size) % size
        if (next == channelIndex) return
        channelIndex = next
        val channel = Channels.ALL[next]
        Log.d(TAG, "key press -> ${channel.name}")
        showChannelCard(channel.name)

        webView.evaluateJavascript(switchScript(channel.pid)) { result ->
            Log.d(TAG, "switch ${channel.name} -> $result")
            if (result?.trim('"') != "ok") loadChannelPage(channel)
        }
    }

    private fun loadChannelPage(channel: Channel) {
        isPlaying = false
        status.text = loadingText(channel.name)
        cover.visibility = View.VISIBLE
        webView.visibility = View.INVISIBLE
        webView.loadUrl(pageUrl(channel.pid))
    }

    private fun showChannelCard(name: String) {
        handler.removeCallbacks(hideCardRunnable)
        channelCard.text = name
        channelCard.visibility = View.VISIBLE
        handler.postDelayed(hideCardRunnable, 3000)
    }

    private fun onPlaying() {
        if (isFinishing || isDestroyed) return
        isPlaying = true
        cover.visibility = View.GONE
        webView.visibility = View.VISIBLE
    }

    private fun onPlaybackStalled(message: String) {
        if (!isFinishing && !isDestroyed) status.text = message
    }

    /**
     * 页内换台失败（取流超时）时不再只弹一句提示，而是整页重载目标频道。
     * 重载走的是初始播放流程，慢一点但能自愈；老人不需要再做任何操作。
     */
    private fun onSwitchFailed() {
        if (isFinishing || isDestroyed) return
        val channel = Channels.ALL.getOrNull(channelIndex)
        if (channel == null) {
            showChannelCard("换台没成功，请再按一次")
            return
        }
        Log.d(TAG, "switch failed, reload ${channel.name}")
        loadChannelPage(channel)
    }

    override fun onPause() {
        super.onPause()
        webView.onPause()
        webView.pauseTimers()
    }

    override fun onResume() {
        super.onResume()
        webView.resumeTimers()
        webView.onResume()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        webView.destroy()
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun loadingText(name: String): String =
        if (name.isEmpty()) "正在打开…" else "正在打开 $name…"

    private fun pageUrl(pid: String) = "https://www.yangshipin.cn/tv/home?pid=$pid"

    private inner class Bridge {
        @JavascriptInterface
        fun onPlaying() {
            Log.d(TAG, "bridge onPlaying")
            runOnUiThread { this@PlayerActivity.onPlaying() }
        }

        @JavascriptInterface
        fun onStalled(message: String) {
            Log.d(TAG, "bridge onStalled $message")
            runOnUiThread { onPlaybackStalled("节目暂时看不了，请按返回键回到频道列表再试一次") }
        }

        @JavascriptInterface
        fun onSwitchFailed() {
            Log.d(TAG, "bridge onSwitchFailed")
            runOnUiThread { this@PlayerActivity.onSwitchFailed() }
        }
    }

    /**
     * 每次注入时把画质档位填进脚本（避免在 JS 里拼字符串）。
     */
    private fun playScript(): String = PLAY_SCRIPT.replace("__YSP_DEFN__", preferredDefn)

    companion object {
        const val EXTRA_PID = "pid"
        const val EXTRA_NAME = "name"
        const val EXTRA_DEFN = "defn"
        private const val TAG = "YspWeb"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        /**
         * 样式让 video 固定铺满整个视口，页面其他内容全部压到下面；
         * 每秒找一次 video，找到后取消静音并播放，
         * 播放成功后通知原生层撤掉黑色遮罩。
         *
         * 另外准备一个全屏冻结层：换台时把当前画面截成一张图盖住网页，
         * 等新流真正出画再撤掉，避免看到网页自己的海报或加载动画。
         */
        private const val PLAY_SCRIPT = """
(function () {
  if (window.__yspFullscreen) return;
  if (!document.head) return;
  window.__yspFullscreen = true;
  var style = document.createElement('style');
  style.innerHTML =
    'html,body{overflow:hidden!important;background:#000!important;}' +
    'video{position:fixed!important;top:0!important;left:0!important;' +
    'width:100vw!important;height:100vh!important;object-fit:contain!important;' +
    'z-index:2147483640!important;background:#000!important;}';
  document.head.appendChild(style);

  var freeze = document.createElement('div');
  freeze.id = '__ysp_freeze';
  freeze.style.cssText =
    'position:fixed;top:0;left:0;right:0;bottom:0;z-index:2147483647;' +
    'background:#000;display:none;';
  var freezeImg = document.createElement('img');
  freezeImg.style.cssText = 'width:100%;height:100%;object-fit:contain;display:block;';
  freeze.appendChild(freezeImg);
  (document.body || document.documentElement).appendChild(freeze);

  var switchGen = 0;
  // 由原生层注入：默认画质档位（hd / shd / fhd）
  var YSP_DEFN = '__YSP_DEFN__';

  function hideFreeze() {
    freeze.style.display = 'none';
    freezeImg.removeAttribute('src');
  }

  // 等新流真正出画的那一帧再揭开冻结层：优先用 requestVideoFrameCallback
  // （首帧呈现即回调），不支持时退化为短延时。
  function revealOnFrame(gen, v) {
    var done = false;
    function reveal() {
      if (done) return;
      done = true;
      if (gen === switchGen) hideFreeze();
    }
    if (v && typeof v.requestVideoFrameCallback === 'function') {
      try {
        v.requestVideoFrameCallback(reveal);
        setTimeout(reveal, 240);
        return;
      } catch (e) {}
    }
    setTimeout(reveal, 80);
  }

  function capture(v) {
    try {
      if (!v || !v.videoWidth || !v.videoHeight) return false;
      var t0 = Date.now();
      // 冻结帧只是盖住换台等待，不需要原分辨率：限制到 1280 宽，
      // 老设备上 drawImage 的 GPU 回读和 toDataURL 都便宜很多。
      var scale = Math.min(1, 1280 / v.videoWidth);
      var c = document.createElement('canvas');
      c.width = Math.round(v.videoWidth * scale);
      c.height = Math.round(v.videoHeight * scale);
      c.getContext('2d').drawImage(v, 0, 0, c.width, c.height);
      freezeImg.src = c.toDataURL('image/jpeg', 0.82);
      console.log('capture ' + c.width + 'x' + c.height + ' +' + (Date.now() - t0) + 'ms');
      return true;
    } catch (e) {
      console.log('capture failed ' + e);
      return false;
    }
  }

  function findTva() {
    function walk(vm, depth) {
      if (!vm || depth > 15) return null;
      var o = vm.${'$'}options || {};
      if ((o.name || o._componentTag) === 'TVA') return vm;
      var children = vm.${'$'}children || [];
      for (var i = 0; i < children.length; i++) {
        var found = walk(children[i], depth + 1);
        if (found) return found;
      }
      return null;
    }
    var app = document.querySelector('#app');
    if (app && app.__vue__) {
      var found = walk(app.__vue__, 0);
      if (found) return found;
    }
    var nodes = document.querySelectorAll('.container');
    for (var i = 0; i < nodes.length; i++) {
      var vm = nodes[i].__vue__;
      while (vm) {
        var o = vm.${'$'}options || {};
        if ((o.name || o._componentTag) === 'TVA') return vm;
        vm = vm.${'$'}parent;
      }
    }
    return null;
  }

  function findLivePlayer() {
    var nodes = document.querySelectorAll('.container');
    for (var i = 0; i < nodes.length; i++) {
      var vm = nodes[i].__vue__;
      while (vm) {
        if (vm.${'$'}data && vm.${'$'}data.qualityList) {
          var p = vm.${'$'}parent;
          while (p && !(p.${'$'}options && p.${'$'}options.methods &&
                        p.${'$'}options.methods.getLiveUrlsByVid)) {
            p = p.${'$'}parent;
          }
          if (p) return p;
        }
        vm = vm.${'$'}parent;
      }
    }
    return null;
  }

  // 网页默认拉 fhd（1080P，单个分片 2.5MB），老设备上首片下载和软解都吃力。
  // 把播放器方法的默认档位改成 shd（720P），换台明显更快，也符合目标设备。
  function patchQuality() {
    var vm = findLivePlayer();
    if (!vm) return null;
    if (vm.__yspQualityPatched) return vm;
    var orig = vm.getLiveUrlsByVid;
    if (typeof orig !== 'function') return null;
    vm.__yspQualityPatched = true;
    vm.__yspOrigGetUrls = orig;
    vm.getLiveUrlsByVid = function (pid, vid, defn, adjust) {
      var t0 = Date.now();
      console.log('resolve start pid=' + pid + ' vid=' + vid + ' defn=' + (defn || YSP_DEFN) + ' t=' + t0);
      var p = orig.call(this, pid, vid, defn || YSP_DEFN, adjust === undefined ? 1 : adjust);
      if (p && typeof p.then === 'function') {
        p.then(
          function () { console.log('resolve done in ' + (Date.now() - t0) + 'ms'); },
          function (e) { console.log('resolve failed in ' + (Date.now() - t0) + 'ms ' + e); }
        );
      }
      return p;
    };
    console.log('quality patch applied defn=' + YSP_DEFN);
    return vm;
  }

  window.__yspSwitch = function (pid) {
    var gen = ++switchGen;
    console.log('switch press pid=' + pid + ' t=' + Date.now());
    var v = document.querySelector('video');
    var beforeSrc = v ? String(v.currentSrc || v.src || '') : '';
    var beforeTime = v ? v.currentTime : 0;
    var captured = capture(v);
    freeze.style.display = 'block';
    if (!captured) console.log('switch capture unavailable, keep previous frame');

    var tva = findTva();
    if (!tva) { hideFreeze(); return 'no-tva'; }
    var playerVm = patchQuality();
    var list = [].concat(tva.tabA || [], tva.tabB || []);
    var target = null;
    for (var i = 0; i < list.length; i++) {
      if (String(list[i].pid) === String(pid)) { target = list[i]; break; }
    }
    if (!target) { hideFreeze(); return 'no-channel'; }
    console.log('switch target pid=' + target.pid + ' streamId=' + target.streamId);

    // changeTV() 会做 router.replace + init()（节目单等请求），换台后要等
    // 300ms 左右才开始取流。播放器实际只依赖 TVA 的 videoConfig（pid/vid），
    // 直接替换这个对象能立即触发播放器的 watcher；失败再退回 changeTV。
    var direct = false;
    try {
      if (tva.videoConfig && target.streamId) {
        var cfg = {};
        for (var k in tva.videoConfig) cfg[k] = tva.videoConfig[k];
        cfg.pid = target.pid;
        cfg.vid = target.streamId;
        if (target.coverUrl) cfg.poster = target.coverUrl;
        tva.tvIndex = target;
        tva.videoConfig = cfg;
        direct = true;
        console.log('switch direct videoConfig t=' + Date.now());
      }
    } catch (e) { console.log('switch direct failed ' + e); }
    if (!direct) {
      try {
        tva.changeTV(target);
        console.log('switch changeTV returned t=' + Date.now());
      } catch (e) {
        hideFreeze();
        return 'err:' + e;
      }
    }

    var deadline = Date.now() + 8000;
    var retried = false;
    var lastWaitLog = 0;
    var timer = setInterval(function () {
      if (gen !== switchGen) {
        // 已经发起了更新的换台，交给新的监视器
        clearInterval(timer);
        return;
      }
      var nv = document.querySelector('video');
      if (Date.now() - lastWaitLog > 1000) {
        lastWaitLog = Date.now();
        console.log('switch wait rs=' + (nv ? nv.readyState : -1) +
          ' paused=' + (nv ? nv.paused : '?') +
          ' t=' + (nv ? Number(nv.currentTime).toFixed(2) : '?') +
          ' src=' + (nv ? String(nv.currentSrc || nv.src).slice(-48) : 'none'));
      }
      if (nv && nv.readyState >= 2 && !nv.paused && nv.videoWidth > 0) {
        var src = String(nv.currentSrc || nv.src || '');
        var restarted = src !== beforeSrc || nv.currentTime < beforeTime - 0.5;
        if (restarted) {
          console.log('switch ready ' + Date.now() + ' t=' + Number(nv.currentTime).toFixed(2) + ' ' + nv.videoWidth + 'x' + nv.videoHeight);
          clearInterval(timer);
          revealOnFrame(gen, nv);
          return;
        }
      }
      if (Date.now() > deadline) {
        // 有些频道可能没有低档位，回落到网页默认的 fhd 再试一次
        var svid = target.streamId;
        if (!retried && svid && playerVm && playerVm.__yspOrigGetUrls) {
          retried = true;
          deadline = Date.now() + 8000;
          console.log('switch retry fhd pid=' + pid + ' streamId=' + svid);
          try {
            playerVm.__yspOrigGetUrls.call(playerVm, String(pid), String(svid), 'fhd', 1);
          } catch (e) {
            console.log('switch retry failed ' + e);
          }
          return;
        }
        clearInterval(timer);
        hideFreeze();
        try { YspHost.onSwitchFailed(); } catch (e) {}
      }
    }, 60);
    return 'ok';
  };

  // 页面首次取流发生在注入之前，站点按默认 fhd 拉流。出画后如果分辨率
  // 高于目标档位，用站点的换档路径原地换到 shd（adjust=0），老设备解码轻一半。
  // 降档期间盖住画面（和换台同一套冻结层），新流就绪再揭开；shd 不可用就退回 fhd。
  function downgradeToShd(v) {
    if (window.__yspDowngraded || YSP_DEFN === 'fhd') return;
    if (!v || v.videoHeight <= 720) return;
    var vm = patchQuality();
    var cfg = vm && vm.videoConfig;
    if (!vm || !cfg || !cfg.pid || !cfg.vid) return;
    window.__yspDowngraded = true;
    var gen = ++switchGen;
    var captured = capture(v);
    freeze.style.display = 'block';
    if (!captured) console.log('downgrade capture unavailable');
    console.log('initial downgrade to ' + YSP_DEFN + ' pid=' + cfg.pid + ' from=' + v.videoHeight);
    try {
      vm.__yspOrigGetUrls.call(vm, String(cfg.pid), String(cfg.vid), YSP_DEFN, 0);
    } catch (e) { console.log('initial downgrade failed ' + e); }

    var retried = false;
    var deadline = Date.now() + 6000;
    var timer = setInterval(function () {
      if (gen !== switchGen) {
        // 用户已经换台，交给换台的监视器
        clearInterval(timer);
        return;
      }
      var nv = document.querySelector('video');
      var ok = nv && nv.readyState >= 2 && !nv.paused && nv.videoWidth > 0 &&
        (retried || nv.videoHeight <= 720);
      if (ok) {
        clearInterval(timer);
        console.log('downgrade ready ' + nv.videoWidth + 'x' + nv.videoHeight);
        revealOnFrame(gen, nv);
        return;
      }
      if (Date.now() > deadline) {
        if (!retried) {
          // 这个频道可能没有 shd，退回 fhd 恢复播放
          retried = true;
          deadline = Date.now() + 6000;
          console.log('downgrade timeout, retry fhd');
          try {
            vm.__yspOrigGetUrls.call(vm, String(cfg.pid), String(cfg.vid), 'fhd', 0);
          } catch (e) { console.log('downgrade retry failed ' + e); }
          return;
        }
        clearInterval(timer);
        console.log('downgrade give up');
        hideFreeze();
      }
    }, 60);
  }

  // 首次进入也要用 shd：播放器的组件可能在页面加载后 1 秒内就取流，
  // 而下面的播放看门狗每秒才跑一次，会错过初始取流。这里每 250ms 试一次，
  // 打上补丁就停（最多试 30 秒）。
  var patchTries = 0;
  var patchTimer = setInterval(function () {
    patchTries++;
    if (patchQuality() || patchTries >= 120) clearInterval(patchTimer);
  }, 250);

  var tries = 0;
  var timer = setInterval(function () {
    tries++;
    var v = document.querySelector('video');
    if (v) {
      console.log('video found at ' + tries + ' readyState=' + v.readyState +
        ' paused=' + v.paused + ' src=' + String(v.currentSrc || v.src).slice(0, 80));
      if (v.paused || v.ended) {
        v.muted = false;
        var p = v.play();
        if (p && p.catch) p.catch(function (e) { console.log('play rejected ' + e); });
      }
      if (!v.paused && v.readyState >= 2) {
        console.log('playing ' + v.videoWidth + 'x' + v.videoHeight);
        patchQuality();
        try { YspHost.onPlaying(); } catch (e) {}
        downgradeToShd(v);        clearInterval(timer);
        return;
      }
    }
    if (tries >= 40) {
      console.log('give up, no playing video after ' + tries + 's');
      try { YspHost.onStalled('timeout'); } catch (e) {}
      clearInterval(timer);
    }
  }, 1000);
})();
"""

        /**
         * 调页面里的 __yspSwitch(pid)：直接改 TVA.videoConfig 让播放器原地换流，
         * 不刷新页面。返回 'ok' 表示已发起切换。
         */
        private fun switchScript(pid: String) = """
(function (pid) {
  try {
    if (typeof window.__yspSwitch !== 'function') return 'no-script';
    return window.__yspSwitch(String(pid));
  } catch (e) {
    return 'err:' + e;
  }
})('$pid')
"""
    }
}
