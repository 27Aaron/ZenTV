package com.yangshipin.player

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.yangshipin.player.ckey.CKey
import com.yangshipin.player.data.Channel
import com.yangshipin.player.data.Channels
import com.yangshipin.player.data.ProgramGuide
import com.yangshipin.player.data.YspClient
import com.yangshipin.player.player.AudioCapability
import com.yangshipin.player.player.NativePlayer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/**
 * 播放页：全屏窗口、加载遮罩、右下角频道提示、遥控器换台按键。
 * 底层播放交给 [NativePlayer]。
 */
class PlayerActivity : Activity(), NativePlayer.Listener {

    private lateinit var channels: List<Channel>
    private lateinit var player: NativePlayer
    private lateinit var channelDrawer: ChannelDrawer
    private lateinit var cover: FrameLayout
    private lateinit var status: TextView
    private lateinit var channelCard: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val hideCardRunnable = Runnable { channelCard.visibility = View.GONE }

    /** 连续失败之后不立刻重连了，隔一会儿再试 */
    private val delayedRetryRunnable = Runnable {
        retryScheduled = false
        val channel = channels.getOrNull(channelIndex) ?: return@Runnable
        Log.d(TAG, "delayed auto-retry (#$failureStreak) ${channel.name}")
        loadChannel(channel, hint = "正在重新连接 ${channel.name}…")
    }

    /**
     * 无缝换台超过一会儿还没出画面，把频道卡片换成「正在打开…」并且不自动隐藏，
     * 免得以为按键没反应。它不会被别的路径顺手带走，所以得自己记着收（见 [cancelSwitchHint]）。
     */
    private val slowSwitchRunnable = Runnable {
        switchingTo?.let {
            loadingCardShown = true
            showChannelCard(loadingText(it), 0)
        }
    }

    /** 节目单到了刷新侧边栏。存成变量，销毁时只清掉自己挂的那个 */
    private val guideListener: () -> Unit = { channelDrawer.refreshPrograms() }

    /** 网络一恢复就重连，不用干等退避计时。回调在系统的线程上，转回主线程再动界面 */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post { retryIfWaiting() }
        }
    }

    private var watchingNetwork = false

    private var retryScheduled = false

    private val isTelevision: Boolean by lazy { isTv() }

    private var initialName: String = ""
    private var channelIndex = -1

    /** 当前频道出过画面 */
    private var isPlaying = false

    /** 无缝换台（换频道或换画质）的目标，新流的首帧出来之前一直是它 */
    private var switchingTo: String? = null

    /** 右下角的卡片现在是那张不自动隐藏的「正在打开…」 */
    private var loadingCardShown = false

    /** 服务端实际给的那一档，可能跟请求的不一样；画质页拿它标「正在看」 */
    private var appliedFn: String = ""

    /** 最近一次真正出过画面的那一档 */
    private var goodFn: String = ""

    /** 换画质还没出画面：记着原来的档位，这一档取不到或者放不出来就退回去 */
    private var qualityRevertFn: String? = null

    /** 换画质的新地址已经交给播放器了：这时失败，上一路已经被顶掉，得重新起播 */
    private var qualitySwitchApplied = false

    private var failureStreak = 0
    private var lastRecoveryAt = 0L
    private var lastBackPressAt = 0L
    private var backInvokedCallback: OnBackInvokedCallback? = null

    /** 冷启动时节目单等首帧出来再取，不跟第一路流抢网络 */
    private var epgRequested = false

    private var reloadOnStart = false

    /** 页面在前台。只有这时候才去管「别的应用把声音抢走了」 */
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        registerBackCallback()

        // cKey 引擎要先初始化，native 要从这里拿 vsKey、包名、guid
        CKey.init(applicationContext)
        // 注册设备指纹要联网，native 那边连接不带超时，放后台线程，别把启动卡住
        CKey.registerEstAsync(applicationContext)

        channels = Channels.all(this)
        val requestedPid = intent.getStringExtra(EXTRA_PID).orEmpty()
        // 指定的频道在清单里找不到（清单更新后这个台没了之类），退回上次看的频道
        val startChannel = if (requestedPid.isEmpty()) {
            Channels.findLastOrDefault(this)
        } else {
            channels.firstOrNull { it.pid == requestedPid } ?: Channels.findLastOrDefault(this)
        }
        val startPid = startChannel.pid
        // 名字是别的应用传进来的，只拿来显示，截短一点
        initialName = intent.getStringExtra(EXTRA_NAME)?.trim()?.take(MAX_NAME_LENGTH)?.ifEmpty { null }
            ?: startChannel.name
        channelIndex = Channels.indexOfPid(channels, startPid)

        player = NativePlayer(this, this)
        player.setDefn(initialDefn())

        channelDrawer = ChannelDrawer(
            this,
            channels,
            onChannelSelected = { selected ->
                val targetIdx = Channels.indexOfPid(channels, selected.pid)
                // 正在看的那个台不用动；不过它要是没放出来，再点一次就是重新起播
                if (targetIdx >= 0 && (targetIdx != channelIndex || !isPlaying)) {
                    switchToIndex(targetIdx)
                }
            },
            onQualitySelected = { def -> applyQuality(def) },
        )
        ProgramGuide.onUpdated = guideListener
        setContentView(buildContentView())
        hideSystemBars()

        channels.getOrNull(channelIndex)?.let { loadChannel(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 应用已经在运行时又被带着频道号拉起（singleTask），直接换到那个台
        val pid = intent.getStringExtra(EXTRA_PID).orEmpty()
        if (pid.isEmpty()) return
        val target = Channels.indexOfPid(channels, pid)
        if (target >= 0 && (target != channelIndex || !isPlaying)) switchToIndex(target)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun buildContentView(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        status = TextView(this).apply {
            setTextColor(Color.rgb(200, 200, 200))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            text = loadingText(initialName)
        }

        cover = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = false
            addView(
                status,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
        }

        val touchOverlay = createTouchOverlay()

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

        val matchParent = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        root.addView(player.view, matchParent)
        root.addView(
            cover,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            touchOverlay,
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
        root.addView(
            channelDrawer.view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        return root
    }

    /**
     * 触屏设备（手机/平板）手势层：轻点呼出选台侧边栏，上下滑换台。
     * 触摸事件都在这里消化，不透传给播放器。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun createTouchOverlay(): View {
        val minSwipeDistance = dp(64).toFloat()
        val minSwipeVelocity = dp(120).toFloat()
        var tapped = false
        val detector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean {
                    tapped = false
                    return true
                }

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    tapped = true
                    return true
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    val start = e1 ?: return false
                    val dy = e2.y - start.y
                    val dx = e2.x - start.x
                    if (abs(dy) > abs(dx) &&
                        abs(dy) >= minSwipeDistance &&
                        abs(velocityY) >= minSwipeVelocity
                    ) {
                        // 上滑切下一个台，下滑切上一个台
                        switchChannel(if (dy < 0) 1 else -1)
                        return true
                    }
                    return false
                }
            },
        )
        return View(this).apply {
            isFocusable = false
            isClickable = true
            // 读屏软件的「点按」直接走 performClick，不经过触摸事件，所以打开侧边栏放在点击监听里
            setOnClickListener { channelDrawer.open(channels.getOrNull(channelIndex)) }
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) resumeIfPaused()
                val handled = detector.onTouchEvent(event)
                // 滑动换台也以 ACTION_UP 收尾，不算点击；真点了一下才回一个 performClick
                if (event.actionMasked == MotionEvent.ACTION_UP && tapped) v.performClick()
                handled
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) resumeIfPaused()
        if (channelDrawer.isOpen) {
            if (channelDrawer.handleKeyEvent(event)) {
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_MENU,
                -> {
                    if (event.repeatCount == 0) {
                        channelDrawer.open(channels.getOrNull(channelIndex))
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_DPAD_LEFT ->
                    return consumeChannelKey(event, -1)

                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT ->
                    return consumeChannelKey(event, 1)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun consumeChannelKey(event: KeyEvent, delta: Int): Boolean {
        // 忽略长按连发，避免老人按久了一秒内连续换台把老设备卡住
        if (event.repeatCount == 0) switchChannel(delta)
        return true
    }

    private fun registerBackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback { handleBackNavigation() }
            backInvokedCallback = callback
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
        }
    }

    @Suppress("DEPRECATION")
    // 清单里开了 enableOnBackInvokedCallback，API 33+ 返回键走的是上面注册的 OnBackInvokedCallback；
    // 这个覆写只在 API 21~32 上被系统调用
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Fallback for API < 33; API 33+ uses OnBackInvokedCallback")
    override fun onBackPressed() {
        handleBackNavigation()
    }

    private fun handleBackNavigation() {
        if (channelDrawer.isOpen) {
            channelDrawer.close()
            // 这一下返回是关侧边栏用的，不算「再按一次退出」的第一下
            lastBackPressAt = 0L
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastBackPressAt <= BACK_EXIT_WINDOW_MS) {
            finish()
        } else {
            lastBackPressAt = now
            showChannelCard("再按一次返回退出", BACK_EXIT_WINDOW_MS)
        }
    }

    private fun switchChannel(delta: Int) {
        if (channelIndex < 0 || channels.size < 2) return
        switchToIndex((channelIndex + delta + channels.size) % channels.size)
    }

    private fun switchToIndex(targetIndex: Int) {
        val channel = channels.getOrNull(targetIndex) ?: return
        cancelDelayedRetry()
        failureStreak = 0
        channelIndex = targetIndex
        Log.d(TAG, "switch -> ${channel.name}")
        showChannelCard(channel.name)

        if (!isPlaying) {
            loadChannel(channel)
            return
        }
        // 无缝换台：上一路一直放到新流出画面。
        // 换画质还没出画面就换了台的话，那一档带着一起走：它真放不出来，到新频道上报错时照样退回原来的档位
        beginSwitchHint(channel.name)
        player.switch(channel)
    }

    /**
     * 画质：启动参数里指定的 > 上次在侧边栏里选的 > 默认档。
     * 可选的档位由服务端按频道下发。
     */
    private fun initialDefn(): String {
        val fromIntent = intent.getStringExtra(EXTRA_DEFN).orEmpty().trim().lowercase(Locale.US)
        return if (fromIntent.isNotEmpty()) fromIntent else Channels.lastDefn(this)
    }

    /**
     * 切换画质：重新取流，原来那路一直放到新画质出画面。
     * 马上出一张卡片说切到了哪一档：侧边栏一关，不提示的话看不出切没切成功。
     */
    private fun applyQuality(definition: YspClient.Definition) {
        val fn = definition.fn
        val channel = channels.getOrNull(channelIndex) ?: return
        // 之前好好在放的那一档：换画质还没出画面的话是最早那一档，不然就是正在放的这一档
        val stable = qualityRevertFn ?: goodFn
        if (fn == stable) {
            // 正在看的就是这一档，不用动。换画质还没出画面的时候点它，是反悔了：回到这一档重新起播
            if (qualityRevertFn != null) {
                Log.d(TAG, "quality switch cancelled, back to $fn")
                showChannelCard(channel.name)
                revertQuality(channel, fn)
            } else if (!isPlaying) {
                // 这会儿没有画面在放（正在等下一次自动重连）：再点一次就是马上重试
                loadChannel(channel)
            }
            return
        }
        // 记下要退回去的那一档。还没出画面就又选了别的，退回去的仍是最早那一档，
        // 不能记成 player 上那个还没验证过的新档位
        if (qualityRevertFn == null) qualityRevertFn = player.defn
        Log.d(TAG, "quality -> $fn")
        qualitySwitchApplied = false
        showChannelCard("画质：${definition.name}")
        beginSwitchHint(channel.name)
        player.switchQuality(fn)
    }

    private fun loadChannel(channel: Channel, hint: String = loadingText(channel.name)) {
        cancelDelayedRetry()
        cancelSwitchHint()
        clearStickyCard()
        isPlaying = false
        status.text = hint
        cover.visibility = View.VISIBLE
        // cKey 引擎彻底起不来（.so 加载失败、初始化出错）：重试多少次都一样，直接把话说明白
        val reason = CKey.unavailableReason()
        if (reason != null) {
            Log.e(TAG, "can't play, cKey engine unavailable: $reason")
            player.stop()
            status.text = "节目看不了：这台设备上的播放组件没加载起来\n关掉应用重新打开试试"
            return
        }
        player.load(channel)
    }

    /** 右下角的频道卡片。[durationMs] 不大于 0 就一直留着，直到下次调用或者出画面 */
    private fun showChannelCard(text: String, durationMs: Long = CHANNEL_CARD_DURATION_MS) {
        handler.removeCallbacks(hideCardRunnable)
        channelCard.text = text
        channelCard.visibility = View.VISIBLE
        if (durationMs > 0) handler.postDelayed(hideCardRunnable, durationMs)
    }

    private fun beginSwitchHint(name: String) {
        switchingTo = name
        handler.removeCallbacks(slowSwitchRunnable)
        handler.postDelayed(slowSwitchRunnable, SLOW_SWITCH_HINT_MS)
    }

    private fun cancelSwitchHint() {
        switchingTo = null
        handler.removeCallbacks(slowSwitchRunnable)
        // 常驻的「正在打开…」只能由这里或者出画面来收，不然会一直盖在正常画面上
        if (loadingCardShown) {
            loadingCardShown = false
            handler.removeCallbacks(hideCardRunnable)
            channelCard.visibility = View.GONE
        }
    }

    /** 节目单不影响播放，取到就刷新侧边栏 */
    private fun requestPrograms() {
        if (epgRequested) return
        epgRequested = true
        ProgramGuide.refresh(this, channels.map { it.pid })
    }

    override fun onDefinitions(definitions: List<YspClient.Definition>, currentFn: String) {
        if (isFinishing || isDestroyed) return
        appliedFn = currentFn
        channelDrawer.setDefinitions(definitions, currentFn)
        if (qualityRevertFn != null) qualitySwitchApplied = true

        // 实际拿到的这一档放不出来（比如 AVS Audio Vivid 3A 的音轨，只有画面没有声音）：
        // 退到默认档重取一次。只退一次，免得服务端一直回同一档时来回打转
        val applied = definitions.firstOrNull { it.fn == currentFn }
        if (applied == null || AudioCapability.isPlayable(applied)) return
        val fallback = definitions.firstOrNull {
            it.fn == YspClient.DEFAULT_DEFN && AudioCapability.isPlayable(it)
        } ?: definitions.firstOrNull { AudioCapability.isPlayable(it) }
        val channel = channels.getOrNull(channelIndex)
        if (fallback != null && channel != null && fallback.fn != player.defn) {
            Log.w(TAG, "quality $currentFn can't be played on this device, fall back to ${fallback.fn}")
            player.setDefn(fallback.fn)
            loadChannel(channel)
        }
    }

    override fun onPlaying() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex)
        cancelDelayedRetry()

        // 只记住真正出过画面的频道：换到一个放不出来的台就退出，下次不该还停在那个台上
        channel?.let { Channels.saveLastPid(this, it.pid) }

        goodFn = appliedFn
        // 换画质之后第一次出画面：要的那一档服务端真给了，并且真放得出来，才记住它
        if (qualityRevertFn != null) {
            qualityRevertFn = null
            if (player.defn == appliedFn) Channels.saveLastDefn(this, appliedFn)
        }

        isPlaying = true
        cover.visibility = View.GONE
        if (loadingCardShown) {
            // 慢换台的提示还挂着，换成频道名，让人看清换到了哪个台
            cancelSwitchHint()
            channel?.let { showChannelCard(it.name) }
        } else {
            switchingTo = null
            handler.removeCallbacks(slowSwitchRunnable)
        }
        requestPrograms()
    }

    override fun onPausedByOtherApp() {
        // 页面自己暂停的（退到了后台）不算。只有在前台、画面停在半道上，才提示一下
        if (!resumed || isFinishing || isDestroyed) return
        // 一直留到接着放了为止：画面停着，屏幕上得一直有句话说明怎么回事
        showChannelCard(pausedText(), 0)
    }

    private fun resumeIfPaused() {
        if (player.playWhenReady) return
        player.resume()
        hideCardIf(pausedText())
    }

    override fun onStalled() {
        // 换台途中上一路卡一下不用管，新流马上就来
        if (isFinishing || isDestroyed || !isPlaying || switchingTo != null) return
        // 一直留到画面恢复，不能自动收
        showChannelCard(STALLED_TEXT, 0)
    }

    override fun onBufferingRecovered() {
        if (isFinishing || isDestroyed) return
        hideCardIf(STALLED_TEXT)
    }

    /**
     * 右下角有两张不自动收的卡片：「正在缓冲…」「画面暂停了…」。
     * 重新起播、退到后台的时候把它们收掉，不然会盖在别的提示上误导人
     */
    private fun clearStickyCard() {
        hideCardIf(STALLED_TEXT)
        hideCardIf(pausedText())
    }

    /** 收掉右下角的卡片，前提是它现在显示的正是 [text]（没被别的提示顶掉） */
    private fun hideCardIf(text: String) {
        if (channelCard.text != text) return
        handler.removeCallbacks(hideCardRunnable)
        channelCard.visibility = View.GONE
    }

    override fun onError(reason: String) {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex) ?: return
        Log.d(TAG, "error on ${channel.name}: $reason")
        failCurrent(channel, "节目暂时看不了，正在重试 ${channel.name}…")
    }

    override fun onStreamLost() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex) ?: return
        failCurrent(channel, "信号不太好，正在重新连接 ${channel.name}…")
    }

    /**
     * 当前这路流出问题了。分两种：
     *
     * - 是换画质换出来的：这一档取不到、或者这台设备放不出来。退回原来的档位，不算这个频道的故障。
     *   不退的话，重试还是撞在同一个档位上，而且这个档位会被记住，下次启动一进来就是坏的。
     * - 其它：走 [recover]。
     */
    private fun failCurrent(channel: Channel, hint: String) {
        val previous = qualityRevertFn ?: run {
            recover(channel, hint)
            return
        }
        Log.w(TAG, "quality ${player.defn} doesn't work ($hint), back to $previous")
        showChannelCard("这个画质暂时看不了，已切回原来的画质", 4000)
        revertQuality(channel, previous)
    }

    private fun revertQuality(channel: Channel, previous: String) {
        qualityRevertFn = null
        cancelSwitchHint()
        player.setDefn(previous)
        // 新画质已经把上一路顶掉了，得重新起播原来的档位；还没顶掉的话上一路还在照常放，不用动。
        // 不过本来就没有画面在放（比如是在「稍后自动重连」里选的画质），得把起播接回去，
        // 不然既没有流、也没排重试
        if (qualitySwitchApplied || !isPlaying) loadChannel(channel)
    }

    /**
     * 起播失败、播放中途断流之后的自动恢复：先立刻重载两次，还不行就拉长间隔再试
     * （15 秒、30 秒、之后每分钟一次），避免断网时反复重连消耗老设备电量和 CPU。
     * 网络一恢复会立刻重连（见 [networkCallback]），不用等到下一个间隔。
     *
     * 一直试下去，不放弃：老盒子经常是开机之后网络才连上，让它自己恢复比让老人去按遥控器强。
     * 上次恢复之后隔了 [STABLE_PLAYBACK_MS] 以上才又出问题，算新的故障，重新从第一次数起。
     */
    private fun recover(channel: Channel, hint: String) {
        cancelDelayedRetry()
        cancelSwitchHint()
        clearStickyCard()
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAt > STABLE_PLAYBACK_MS) failureStreak = 0
        lastRecoveryAt = now
        failureStreak++

        if (failureStreak <= MAX_IMMEDIATE_RECOVERIES) {
            Log.d(TAG, "recover (#$failureStreak) ${channel.name}")
            loadChannel(channel, hint)
            return
        }
        val step = (failureStreak - MAX_IMMEDIATE_RECOVERIES - 1).coerceIn(0, MAX_BACKOFF_STEPS)
        val delayMs = min(RECOVERY_BASE_DELAY_MS shl step, RECOVERY_MAX_DELAY_MS)
        Log.d(TAG, "recover (#$failureStreak) ${channel.name} in $delayMs ms")
        // 停掉这路流：不占网络、不刷新 m3u8，也不能让它的声音在遮罩底下响
        player.stop()
        isPlaying = false
        status.text = giveUpText()
        cover.visibility = View.VISIBLE
        retryScheduled = true
        handler.postDelayed(delayedRetryRunnable, delayMs)
    }

    private fun cancelDelayedRetry() {
        retryScheduled = false
        handler.removeCallbacks(delayedRetryRunnable)
    }

    private fun retryIfWaiting() {
        if (!retryScheduled) return
        // 网络时断时续的时候这个回调会连着来，别跟着连发
        if (SystemClock.elapsedRealtime() - lastRecoveryAt < NETWORK_RETRY_MIN_GAP_MS) return
        Log.d(TAG, "network is back, retry now")
        delayedRetryRunnable.run()
    }

    private fun watchNetwork(enable: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || enable == watchingNetwork) return
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            if (enable) {
                manager.registerDefaultNetworkCallback(networkCallback)
            } else {
                manager.unregisterNetworkCallback(networkCallback)
            }
            watchingNetwork = enable
        } catch (t: Throwable) {
            // 注册不上就算了，还有退避计时兜着
            Log.w(TAG, "network callback: $enable failed", t)
        }
    }

    override fun onStart() {
        super.onStart()
        watchNetwork(true)
        if (!reloadOnStart) return
        reloadOnStart = false
        // 回到前台重新起播。节目单多半也过期了，顺手看一眼
        channels.getOrNull(channelIndex)?.let { loadChannel(it) }
        ProgramGuide.refresh(this, channels.map { it.pid })
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        resumeIfPaused()
    }

    override fun onPause() {
        resumed = false
        player.pause()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // 后台不拉流：解码器和缓冲都放掉，回到前台重新起播
        watchNetwork(false)
        cancelDelayedRetry()
        cancelSwitchHint()
        clearStickyCard()
        reloadOnStart = true
        player.stop()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backInvokedCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backInvokedCallback = null
        }
        // 只清自己挂上去的那个。页面重建时新页面的回调已经挂上了，不能顺手清掉
        if (ProgramGuide.onUpdated === guideListener) ProgramGuide.onUpdated = null
        handler.removeCallbacksAndMessages(null)
        channelDrawer.destroy()
        player.release()
        super.onDestroy()
    }

    private fun loadingText(name: String): String =
        if (name.isEmpty()) "正在打开…" else "正在打开 $name…"

    private fun giveUpText(): String {
        val howToSwitch = if (isTelevision) "按上下键" else "轻点屏幕"
        return "节目暂时看不了，稍后会自动重连\n也可以${howToSwitch}换个频道"
    }

    /** 「画面暂停了」卡片上那句话：遥控器跟触屏说法不一样 */
    private fun pausedText(): String =
        if (isTelevision) PAUSED_TEXT_TV else PAUSED_TEXT_TOUCH

    companion object {
        const val EXTRA_PID = "pid"
        const val EXTRA_NAME = "name"
        const val EXTRA_DEFN = "defn"

        private const val TAG = "YspPlayer"
        private const val CHANNEL_CARD_DURATION_MS = 3000L
        private const val BACK_EXIT_WINDOW_MS = 2000L

        /** 无缝换台超过这么久还没出画面，就把频道卡片换成「正在打开…」 */
        private const val SLOW_SWITCH_HINT_MS = 1200L

        private const val MAX_NAME_LENGTH = 20

        private const val MAX_IMMEDIATE_RECOVERIES = 2

        /** 之后每次失败把重试间隔翻倍，最多翻这么多倍（15 秒 → 30 秒 → 60 秒） */
        private const val MAX_BACKOFF_STEPS = 2

        private const val RECOVERY_BASE_DELAY_MS = 15_000L
        private const val RECOVERY_MAX_DELAY_MS = 60_000L

        private const val NETWORK_RETRY_MIN_GAP_MS = 3_000L

        private const val STALLED_TEXT = "网络较慢，正在缓冲…"
        private const val PAUSED_TEXT_TV = "画面暂停了，按任意键继续"
        private const val PAUSED_TEXT_TOUCH = "画面暂停了，点一下屏幕继续"

        /** 上次恢复之后稳定播放超过这么久，再出问题算新的故障 */
        private const val STABLE_PLAYBACK_MS = 30_000L
    }
}
