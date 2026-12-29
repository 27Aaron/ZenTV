package com.zentv.app

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.zentv.app.data.CatchupGuides
import com.zentv.app.data.CatchupPolicy
import com.zentv.app.data.CatchupProgram
import com.zentv.app.data.Channel

/**
 * 播放页右侧的「节目单」面板：
 * - 左侧选台栏管换台，这个面板只管当前频道的 7 天节目单，两者互斥（打开一个就收起另一个）；
 * - 展开时画面缩到面板左侧，和左侧栏的右侧缩小预览镜像；
 * - 电视：直播态按右键打开，上下选档、左右换天、确定起播、返回/菜单收起；
 * - 手机：从右半屏往中间滑出，面板上向右滑收起，点画面或按返回也可以。
 *
 * 列表本身沿用 [CatchupPanel]，数据走 [CatchupGuides] 的按频道缓存（30 分钟、打开才取）。
 */
internal class GuidePanel(
    private val context: Context,
    private val onProgramSelected: (String, CatchupProgram) -> Unit,
    private val onLiveSelected: () -> Unit,
    private val onVisibilityChanged: (Boolean) -> Unit = {},
    onDragProgress: (Float) -> Unit = {},
    onDragCanceled: () -> Unit = {},
) {
    private val selectOnTap = !context.isTv()

    private val catchupPanel = CatchupPanel(
        context,
        onProgramSelected = { pid, program -> activateRow { onProgramSelected(pid, program) } },
        onLiveSelected = { activateRow { onLiveSelected() } },
    )

    private var boundChannel: Channel? = null
    private var watchingStartAtSec: Long? = null
    /** 已在最早可回看日（无法继续往更早跳天）时上次按左键的时刻；350ms 内再按一次左键收起面板回到视频 */
    private var lastLeftTapAtMs: Long = 0L

    private val edgePanel = EdgeDrawerPanel(
        context = context,
        edge = EdgeDrawerPanel.Edge.END,
        onRequestClose = { close() },
        onDragProgress = onDragProgress,
        onDragCanceled = onDragCanceled,
    )

    /** 屏幕右侧的挖孔安全区（px），由播放页按窗口的 displayCutout 传进来 */
    private var cutoutRight = 0
    private var cutoutTop = 0
    private var cutoutBottom = 0

    val view: View
        get() = edgePanel.root

    val panelWidth: Int
        get() = edgePanel.panelWidth

    val isOpen: Boolean
        get() = edgePanel.isOpen

    init {
        applyPanelPadding()
        edgePanel.panel.addView(
            catchupPanel.view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        updateLayoutForScreenWidth()
    }

    fun open(channel: Channel?, watchingStartAtSec: Long?) {
        lastLeftTapAtMs = 0L
        if (isOpen) {
            showFor(channel, watchingStartAtSec)
            return
        }
        prepare(channel, watchingStartAtSec)
        edgePanel.animateOpen()
        onVisibilityChanged(true)
    }

    /** 手机从右半屏往中间拉出面板的起手：把面板摆到右边界外、准备好内容，等待跟手推进 */
    fun beginPullOpen(channel: Channel?, watchingStartAtSec: Long?) {
        if (isOpen) return
        prepare(channel, watchingStartAtSec)
        edgePanel.beginPullOpen()
    }

    /** 跟手向左拉出进度：[openFraction] 0 = 完全收起，1 = 完全展开 */
    fun updatePullOpen(openFraction: Float) {
        edgePanel.updatePullOpen(openFraction)
    }

    /** 松手决定是否完成拉出；[commit] 为真从当前位置滑到展开，否则弹回屏幕外隐藏 */
    fun finishPullOpen(commit: Boolean) {
        if (isOpen || edgePanel.root.visibility != View.VISIBLE) return
        if (!commit) {
            catchupPanel.setVisible(false)
        }
        edgePanel.finishPullOpen(commit)
        if (commit) {
            onVisibilityChanged(true)
        }
    }

    fun close(immediate: Boolean = false) {
        lastLeftTapAtMs = 0L
        val wasOpen = isOpen
        catchupPanel.setVisible(false)
        edgePanel.animateClose(immediate)
        if (wasOpen) onVisibilityChanged(false)
    }

    fun destroy() {
        edgePanel.destroy()
        catchupPanel.destroy()
    }

    /**
     * 播放页真的换到别的台了（出画、外部拉起等）：面板开着就换成这个台的节目单。
     * 手机上点选回看时频道不变，这里自然什么都不做，列表状态由 [setWatchingCatchup] 更新。
     */
    fun setPlayingChannel(channel: Channel?) {
        val target = channel ?: return
        if (boundChannel?.pid == target.pid) return
        boundChannel = target
        if (isOpen) applyData(resetFocus = true)
    }

    /** 播放页正在回看的起点（服务器时间，秒）；普通直播传 null。面板开着时同步「回看中」标记 */
    fun setWatchingCatchup(startAtSec: Long?) {
        if (watchingStartAtSec == startAtSec) return
        watchingStartAtSec = startAtSec
        if (isOpen) applyData(resetFocus = true, scrollToFocus = !selectOnTap)
    }

    /** 回看节目单到了/变了：面板开着就就地刷新（保留当前浏览光标） */
    fun refresh() {
        if (isOpen) applyData(resetFocus = false)
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isOpen) return false
        if (event.action != KeyEvent.ACTION_DOWN) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_GUIDE,
            -> {
                if (event.repeatCount == 0) {
                    lastLeftTapAtMs = 0L
                    edgePanel.root.playTvSound(SoundEffectConstants.CLICK)
                    close()
                }
                true
            }

            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                lastLeftTapAtMs = 0L
                edgePanel.root.playTvSound(SoundEffectConstants.NAVIGATION_UP)
                catchupPanel.step(-1)
                true
            }

            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                lastLeftTapAtMs = 0L
                edgePanel.root.playTvSound(SoundEffectConstants.NAVIGATION_DOWN)
                catchupPanel.step(1)
                true
            }

            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (event.repeatCount == 0) {
                    if (catchupPanel.stepDay(-1)) {
                        lastLeftTapAtMs = 0L
                        edgePanel.root.playTvSound(SoundEffectConstants.NAVIGATION_LEFT)
                    } else {
                        val nowMs = SystemClock.uptimeMillis()
                        if (lastLeftTapAtMs > 0L && nowMs - lastLeftTapAtMs <= DOUBLE_TAP_CLOSE_MS) {
                            lastLeftTapAtMs = 0L
                            edgePanel.root.playTvSound(SoundEffectConstants.CLICK)
                            close()
                        } else {
                            lastLeftTapAtMs = nowMs
                            edgePanel.root.playTvSound(SoundEffectConstants.NAVIGATION_LEFT)
                        }
                    }
                }
                true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.repeatCount == 0) {
                    lastLeftTapAtMs = 0L
                    edgePanel.root.playTvSound(SoundEffectConstants.NAVIGATION_RIGHT)
                    catchupPanel.stepDay(1)
                }
                true
            }

            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            -> {
                if (event.repeatCount == 0) {
                    lastLeftTapAtMs = 0L
                    edgePanel.root.playTvSound(SoundEffectConstants.CLICK)
                    catchupPanel.selectFocused()
                }
                true
            }

            else -> false
        }
    }

    /**
     * 屏幕右侧的挖孔/刘海安全区：面板宽度不变，把右、上、下内边距往里让，
     * 左侧缩小预览和停靠浮层都是按 [panelWidth] 定位的，面板本身不能挪。
     */
    fun setCutoutInsets(right: Int, top: Int, bottom: Int) {
        if (right == cutoutRight && top == cutoutTop && bottom == cutoutBottom) return
        cutoutRight = right
        cutoutTop = top
        cutoutBottom = bottom
        applyPanelPadding()
    }

    private fun applyPanelPadding() {
        edgePanel.panel.setPadding(
            context.dp(PANEL_INNER_PADDING_DP),
            context.dp(PANEL_TOP_PADDING_DP) + cutoutTop,
            context.dp(PANEL_OUTER_PADDING_DP) + cutoutRight,
            context.dp(PANEL_BOTTOM_PADDING_DP) + cutoutBottom,
        )
    }

    /** 窗口尺寸变化（分屏、折叠屏展开、投屏分辨率切换）时按实际容器宽度重算面板和列表密度 */
    fun updateLayoutForScreenWidth(availableWidthPx: Int = 0) {
        if (!edgePanel.updateLayoutForScreenWidth(availableWidthPx)) return
        catchupPanel.setCompact(edgePanel.isCompactPanel())
    }

    private fun prepare(channel: Channel?, watching: Long?) {
        boundChannel = channel
        watchingStartAtSec = watching
        updateLayoutForScreenWidth()
        catchupPanel.setVisible(true)
        applyData(resetFocus = true)
    }

    private fun showFor(channel: Channel?, watching: Long?) {
        boundChannel = channel
        watchingStartAtSec = watching
        applyData(resetFocus = true)
    }

    /**
     * 「节目单」页的数据：取缓存；过期就经 CatchupGuides 后台拉一份，
     * 到了由播放页的 onUpdated 回调进来（[refresh]）。
     */
    private fun applyData(resetFocus: Boolean, scrollToFocus: Boolean = resetFocus) {
        val channel = boundChannel
        if (channel == null) {
            catchupPanel.showUnavailable("", unsupported = true)
            return
        }
        if (!CatchupPolicy.canCatchup(channel.pid)) {
            // DRM / 服务端暂停信号的频道：直接不摆节目单，免得好不容易选中一档才发现放不了
            catchupPanel.showUnavailable(
                channel.name,
                unsupported = true,
                message = CatchupPolicy.blockedMessage(channel.pid),
            )
            return
        }
        CatchupGuides.ensure(context, channel.pid)
        val guide = CatchupGuides.guide(channel.pid)
        when {
            guide != null && !guide.channelPlayable -> catchupPanel.showUnavailable(channel.name, unsupported = true)
            guide != null -> catchupPanel.setData(
                channel.pid,
                channel.name,
                guide,
                watchingStartAtSec,
                resetFocus = resetFocus,
                scrollToFocus = scrollToFocus,
            )
            CatchupGuides.isFailed(channel.pid) -> catchupPanel.showUnavailable(channel.name, unsupported = false)
            else -> catchupPanel.showLoading(channel.name)
        }
    }

    private fun activateRow(action: () -> Unit) {
        // 电视上选中一档先收起面板再起播，和选台一个路数；手机上点选后面板留着接着挑
        if (selectOnTap) {
            action()
        } else {
            close()
            action()
        }
    }

    private companion object {
        const val PANEL_OUTER_PADDING_DP = 18
        const val PANEL_INNER_PADDING_DP = 6
        const val PANEL_TOP_PADDING_DP = 18
        const val PANEL_BOTTOM_PADDING_DP = 10
        /** 面板内快速连按两下左键收起回到视频的判定窗口（毫秒） */
        const val DOUBLE_TAP_CLOSE_MS = 350L
    }
}
