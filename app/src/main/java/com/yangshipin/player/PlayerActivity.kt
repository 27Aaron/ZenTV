package com.yangshipin.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
import android.widget.FrameLayout
import android.widget.TextView

/**
 * 播放页：负责全屏窗口、加载遮罩、右下角频道提示和遥控器换台按键。
 * 底层网页加载、脚本注入和 JS 桥接全部交给 [YspWebPlayer] 处理。
 */
class PlayerActivity : Activity(), YspWebPlayer.Listener {

    private lateinit var channels: List<Channel>
    private lateinit var player: YspWebPlayer
    private lateinit var cover: FrameLayout
    private lateinit var status: TextView
    private lateinit var channelCard: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val hideCardRunnable = Runnable { channelCard.visibility = View.GONE }

    /**
     * 网页播放器默认拉 fhd（1080P，单个分片约 2.5MB），老设备上首片下载和软解都吃力。
     * 默认降到 shd（720P）：换台更快、解码压力减半；频道没有 shd 时自动回落 fhd。
     */
    private val preferredDefn: String by lazy {
        YspWebPlayer.normalizeDefn(intent.getStringExtra(EXTRA_DEFN))
    }

    private var initialName: String = ""
    private var channelIndex = -1
    private var isPlaying = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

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

        player = YspWebPlayer(this, preferredDefn, this)
        setContentView(buildContentView())
        hideSystemBars()

        player.load(startPid)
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
            text = loadingText(initialName)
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
        return root
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val delta = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_DPAD_LEFT -> -1
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                else -> 0
            }
            if (delta != 0) {
                // 忽略长按连发，避免老人按久了一秒内连续截屏换台把老设备卡住
                if (event.repeatCount == 0) {
                    switchChannel(delta)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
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
        channelIndex = targetIndex
        Channels.saveLastPid(this, channel.pid)
        Log.d(TAG, "switch -> ${channel.name}")
        showChannelCard(channel.name)

        if (!isPlaying) {
            loadChannelPage(channel)
            return
        }
        player.switchChannel(channel.pid) {
            loadChannelPage(channel)
        }
    }

    private fun loadChannelPage(channel: Channel) {
        isPlaying = false
        status.text = loadingText(channel.name)
        cover.visibility = View.VISIBLE
        player.view.visibility = View.INVISIBLE
        player.load(channel.pid)
    }

    private fun showChannelCard(name: String) {
        handler.removeCallbacks(hideCardRunnable)
        channelCard.text = name
        channelCard.visibility = View.VISIBLE
        handler.postDelayed(hideCardRunnable, CHANNEL_CARD_DURATION_MS)
    }

    override fun onPlaying() {
        if (isFinishing || isDestroyed) return
        isPlaying = true
        cover.visibility = View.GONE
        player.view.visibility = View.VISIBLE
    }

    override fun onStalled(reason: String) {
        if (!isFinishing && !isDestroyed) {
            status.text = "节目暂时看不了，请按返回键回到频道列表再试一次"
        }
    }

    /**
     * 页内换台失败（取流超时）时整页重载目标频道。
     * 重载走的是初始播放流程，慢一点但能自愈；老人不需要再做任何操作。
     */
    override fun onSwitchFailed() {
        if (isFinishing || isDestroyed) return
        val channel = channels.getOrNull(channelIndex)
        if (channel == null) {
            showChannelCard("换台没成功，请再按一次")
            return
        }
        Log.d(TAG, "switch failed, reload ${channel.name}")
        loadChannelPage(channel)
    }

    override fun onPause() {
        super.onPause()
        player.pause()
    }

    override fun onResume() {
        super.onResume()
        player.resume()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player.destroy()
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

        fun start(context: Context, channel: Channel) {
            context.startActivity(
                Intent(context, PlayerActivity::class.java)
                    .putExtra(EXTRA_PID, channel.pid)
                    .putExtra(EXTRA_NAME, channel.name),
            )
        }
    }
}
