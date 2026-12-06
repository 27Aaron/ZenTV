package com.yangshipin.player

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
import com.yangshipin.player.player.NativePlayer
import kotlin.math.abs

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
    private val delayedRetryRunnable = Runnable {
        val channel = channels.getOrNull(channelIndex) ?: return@Runnable
        Log.d(TAG, "delayed auto-retry ${channel.name}")
        loadChannel(channel, hint = "正在重新连接 ${channel.name}…")
    }

    /**
     * 画质：默认 shd(720P)，老设备解码压力小一半，换台也快。
     * 可选项由服务端按频道下发。
     */
    private val preferredDefn: String by lazy {
        val raw = intent.getStringExtra(EXTRA_DEFN).orEmpty().lowercase()
        if (raw.isNotBlank()) raw else NativePlayer.DEFAULT_DEFN
    }

    private var initialName: String = ""
    private var channelIndex = -1
    private var isPlaying = false
    private var lastBackPressAt = 0L
    private var consecutiveRecoveryCount = 0
    private var lastRecoveryAt = 0L
    private var backInvokedCallback: OnBackInvokedCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        registerBackCallback()

        // cKey 引擎要先初始化，native 要从这里拿 vsKey、包名、guid
        CKey.init(this)
        CKey.registerEst(this)

        channels = Channels.all(this)
        val requestedPid = intent.getStringExtra(EXTRA_PID).orEmpty()
        val startChannel = if (requestedPid.isNotEmpty()) {
            channels.firstOrNull { it.pid == requestedPid }
        } else {
            Channels.findLastOrDefault(this)
        }
        val startPid = startChannel?.pid ?: requestedPid
        initialName = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotEmpty() }
            ?: startChannel?.name.orEmpty()
        channelIndex = Channels.indexOfPid(channels, startPid)
        if (startPid.isNotEmpty()) {
            Channels.saveLastPid(this, startPid)
        }

        player = NativePlayer(this, this)
        player.setDefn(preferredDefn)

        channelDrawer = ChannelDrawer(
            this,
            channels,
            onChannelSelected = { selected ->
                val targetIdx = Channels.indexOfPid(channels, selected.pid)
                if (targetIdx >= 0 && (targetIdx != channelIndex || !isPlaying)) {
                    switchToIndex(targetIdx)
                }
            },
            onQualitySelected = { fn -> applyQuality(fn) },
        )
        ProgramGuide.onUpdated = { channelDrawer.refreshPrograms() }
        setContentView(buildContentView())
        hideSystemBars()

        // 节目单不影响播放，后台慢慢取
        ProgramGuide.refresh(this, channels.map { it.pid })

        val first = channels.getOrNull(channelIndex)
        if (first != null) {
            loadChannel(first)
        } else {
            status.text = "没有找到频道"
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildContentView(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        status = TextView(this).apply {
            setTextColor(Color.rgb(200, 200, 200))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            gravity = Gravity.CENTER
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
        val detector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    channelDrawer.open(channels.getOrNull(channelIndex))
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
            setOnTouchListener { _, event -> detector.onTouchEvent(event) }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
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
            }
            val delta = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_DPAD_LEFT -> -1
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                else -> 0
            }
            if (delta != 0) {
                // 忽略长按连发，避免老人按久了一秒内连续换台把老设备卡住
                if (event.repeatCount == 0) {
                    switchChannel(delta)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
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
    @SuppressLint("GestureBackNavigation") // API 33+ 已通过 OnBackInvokedCallback 处理，此处仅兜底低版本
    @Deprecated("Fallback for API < 33; API 33+ uses OnBackInvokedCallback")
    override fun onBackPressed() {
        handleBackNavigation()
    }

    private fun handleBackNavigation() {
        if (channelDrawer.isOpen) {
            channelDrawer.close()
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
        if (!isPlaying || channelIndex < 0 || channels.isEmpty()) return
        val size = channels.size
        val next = (channelIndex + delta + size) % size
        if (next == channelIndex) return
        switchToIndex(next)
    }

    private fun switchToIndex(targetIndex: Int) {
        val channel = channels.getOrNull(targetIndex) ?: return
        handler.removeCallbacks(delayedRetryRunnable)
        consecutiveRecoveryCount = 0
        channelIndex = targetIndex
        Channels.saveLastPid(this, channel.pid)
        Log.d(TAG, "switch -> ${channel.name}")
        showChannelCard(channel.name)

        if (!isPlaying) {
            loadChannel(channel)
            return
        }
        player.switch(channel)
    }

    private fun loadChannel(channel: Channel, hint: String = loadingText(channel.name)) {
        handler.removeCallbacks(delayedRetryRunnable)
        isPlaying = false
        status.text = hint
        cover.visibility = View.VISIBLE
        player.load(channel)
    }

    private fun showChannelCard(text: String, durationMs: Long = CHANNEL_CARD_DURATION_MS) {
        handler.removeCallbacks(hideCardRunnable)
        channelCard.text = text
        channelCard.visibility = View.VISIBLE
        handler.postDelayed(hideCardRunnable, durationMs)
    }

    override fun onDefinitions(definitions: List<YspClient.Definition>, currentFn: String) {
        if (isFinishing || isDestroyed) return
        channelDrawer.setDefinitions(definitions, currentFn)
    }

    /** 切换画质：重新取流 */
    private fun applyQuality(fn: String) {
        if (fn == player.defn) return
        Log.d(TAG, "quality -> $fn")
        player.switchQuality(fn)
    }

    override fun onPlaying() {
        if (isFinishing || isDestroyed) return
        handler.removeCallbacks(delayedRetryRunnable)
        consecutiveRecoveryCount = 0
        isPlaying = true
        cover.visibility = View.GONE
    }

    override fun onStalled(reason: String) {
        if (isFinishing || isDestroyed) return
        status.text = "网络较慢，正在连接…"
    }

    override fun onError(reason: String) {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex)
        if (channel != null && consecutiveRecoveryCount < 1) {
            consecutiveRecoveryCount++
            Log.d(TAG, "play error ($reason), auto-retry ${channel.name}")
            loadChannel(channel, hint = "节目暂时看不了，正在重试 ${channel.name}…")
            return
        }
        status.text = "节目暂时看不了，请按确定键或轻点屏幕切换其他频道"
    }

    /**
     * 播放中途断流：先立即重载，连续多次失败后拉长重试间隔，
     * 避免断网时反复重连消耗老设备电量和 CPU。
     */
    override fun onStreamLost() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex) ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAt < RECOVERY_COOLDOWN_MS) return
        lastRecoveryAt = now
        consecutiveRecoveryCount++

        if (consecutiveRecoveryCount <= MAX_IMMEDIATE_RECOVERIES) {
            Log.d(TAG, "stream lost (#$consecutiveRecoveryCount), reload ${channel.name}")
            loadChannel(channel, hint = "画面卡住了，正在重新连接 ${channel.name}…")
        } else {
            Log.d(TAG, "stream lost repeatedly (#$consecutiveRecoveryCount), backoff retry")
            isPlaying = false
            status.text = "网络好像断了，稍后自动重连…"
            cover.visibility = View.VISIBLE
            handler.removeCallbacks(delayedRetryRunnable)
            handler.postDelayed(delayedRetryRunnable, BACKOFF_RETRY_DELAY_MS)
        }
    }

    override fun onPause() {
        super.onPause()
        player.pause()
    }

    override fun onResume() {
        super.onResume()
        player.resume()
        // 回到前台，节目单多半已经过期
        ProgramGuide.refresh(this, channels.map { it.pid })
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backInvokedCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backInvokedCallback = null
        }
        ProgramGuide.onUpdated = null
        handler.removeCallbacksAndMessages(null)
        channelDrawer.destroy()
        player.release()
        super.onDestroy()
    }

    private fun loadingText(name: String): String =
        if (name.isEmpty()) "正在打开…" else "正在打开 $name…"

    companion object {
        const val EXTRA_PID = "pid"
        const val EXTRA_NAME = "name"
        const val EXTRA_DEFN = "defn"

        private const val TAG = "YspPlayer"
        private const val CHANNEL_CARD_DURATION_MS = 3000L
        private const val BACK_EXIT_WINDOW_MS = 2000L
        private const val RECOVERY_COOLDOWN_MS = 15_000L
        private const val BACKOFF_RETRY_DELAY_MS = 15_000L
        private const val MAX_IMMEDIATE_RECOVERIES = 2
    }
}
