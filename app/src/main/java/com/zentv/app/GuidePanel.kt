package com.zentv.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.zentv.app.data.CatchupGuides
import com.zentv.app.data.CatchupPolicy
import com.zentv.app.data.CatchupProgram
import com.zentv.app.data.Channel
import kotlin.math.abs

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
    private val onDragProgress: (Float) -> Unit = {},
    private val onDragCanceled: () -> Unit = {},
) {
    private val selectOnTap = !context.isTv()

    private val catchupPanel = CatchupPanel(
        context,
        onProgramSelected = { pid, program -> activateRow { onProgramSelected(pid, program) } },
        onLiveSelected = { activateRow { onLiveSelected() } },
    )

    private var boundChannel: Channel? = null
    private var watchingStartAtSec: Long? = null

    private val root: FrameLayout = object : FrameLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (!isOpen) return false
            return super.dispatchTouchEvent(ev)
        }
    }.apply {
        setBackgroundColor(Color.TRANSPARENT)
        visibility = View.GONE
        isClickable = true
        setOnClickListener { close() }
    }

    private val viewConfig = ViewConfiguration.get(context)
    private val touchSlop = viewConfig.scaledTouchSlop

    private var resetSwipeGesture: () -> Unit = {}

    private val panel: LinearLayout = object : LinearLayout(context) {
        /**
         * 面板上向右滑收起。主方向判为纵向时一律不拦，列表照常滚动。
         * 坐标一律用屏幕坐标（rawX/rawY）：面板自己会跟着手指横向移动，
         * 相对面板的 ev.x 每帧都被自己的位移抵消一部分，拿它算会把手势算两遍。
         */
        private var downX = 0f
        private var downY = 0f
        private var startTranslation = 0f
        private var decided = false
        private var swiping = false
        private var crossedCloseThreshold = false
        private var tracker: VelocityTracker? = null

        init {
            resetSwipeGesture = { endGesture() }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!isOpen) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startTranslation = translationX
                    decided = false
                    swiping = false
                    crossedCloseThreshold = false
                    animate().cancel()
                    recycleTracker()
                    tracker = VelocityTracker.obtain()
                    track(ev)
                }

                MotionEvent.ACTION_MOVE -> {
                    track(ev)
                    if (!decided) {
                        val dx = ev.rawX - downX
                        val dy = ev.rawY - downY
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            decided = true
                            swiping = dx > 0 && abs(dx) > abs(dy) * SWIPE_DOMINANCE
                            if (swiping) {
                                translationX = (startTranslation + dx).coerceIn(0f, width.toFloat())
                                reportDrag()
                                return true
                            }
                        }
                    }
                    if (swiping) return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!swiping) {
                        recycleTracker()
                        // 滑入/回弹动画可能在 ACTION_DOWN 时被取消在半路：没进入横向滑动的手势
                        // （点击、纵向滚动）结束时把面板送回展开位，别让它一直歪着
                        if (translationX != 0f) snapBack()
                    }
                }
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!swiping) return super.onTouchEvent(ev)
            track(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    translationX = (startTranslation + (ev.rawX - downX)).coerceIn(0f, width.toFloat())
                    reportDrag()
                }

                MotionEvent.ACTION_UP -> {
                    tracker?.computeCurrentVelocity(1000)
                    val velocityX = tracker?.xVelocity ?: 0f
                    val draggedFar = translationX >= width * CLOSE_DRAG_FRACTION
                    val flingThresholdPx = CLOSE_FLING_VELOCITY_DP * resources.displayMetrics.density
                    if (draggedFar || velocityX >= flingThresholdPx) {
                        close()
                    } else {
                        onDragCanceled()
                        snapBack()
                    }
                    endGesture()
                }

                MotionEvent.ACTION_CANCEL -> {
                    onDragCanceled()
                    snapBack()
                    endGesture()
                }
            }
            return true
        }

        private fun reportDrag() {
            val w = width
            if (w <= 0) return
            val progress = (translationX / w).coerceIn(0f, 1f)
            val crossed = progress >= CLOSE_DRAG_FRACTION
            if (crossed != crossedCloseThreshold) {
                crossedCloseThreshold = crossed
                if (crossed) hapticTick()
            }
            onDragProgress(progress)
        }

        private val edgeDividerPaint = Paint().apply {
            color = PANEL_EDGE_DIVIDER_COLOR
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            // 暗场景/黑边下给纯黑面板内侧补一条 1px 极淡分隔线，保持视觉边界清晰
            if (width > 0 && height > 0) {
                canvas.drawRect(0f, 0f, 1f, height.toFloat(), edgeDividerPaint)
            }
        }

        private fun snapBack() {
            val remaining = if (width > 0) (translationX / width.toFloat()) else 1f
            animate()
                .translationX(0f)
                .setDuration(Motion.scaledDuration(Motion.DRAWER_SNAP_BACK_MS, remaining))
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .start()
        }

        private fun endGesture() {
            swiping = false
            decided = false
            crossedCloseThreshold = false
            recycleTracker()
        }

        private fun recycleTracker() {
            tracker?.recycle()
            tracker = null
        }

        /**
         * 速度也要按屏幕坐标喂给 VelocityTracker：手指在面板内的相对位置整段手势几乎不变，
         * 用相对坐标算出来的速度接近 0，「甩一下就收起」就失效了。
         */
        private fun track(ev: MotionEvent) {
            val tracker = tracker ?: return
            val copy = MotionEvent.obtain(ev)
            copy.setLocation(ev.rawX, ev.rawY)
            tracker.addMovement(copy)
            copy.recycle()
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.BLACK)
        isClickable = true
        setPadding(
            context.dp(PANEL_INNER_PADDING_DP),
            context.dp(PANEL_TOP_PADDING_DP),
            context.dp(PANEL_OUTER_PADDING_DP),
            context.dp(PANEL_BOTTOM_PADDING_DP),
        )
        addView(
            catchupPanel.view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
    }

    private var containerWidthPx = context.resources.displayMetrics.widthPixels
    private var lastScreenWidth = -1

    /** 屏幕右侧的挖孔安全区（px），由播放页按窗口的 displayCutout 传进来 */
    private var cutoutRight = 0
    private var cutoutTop = 0
    private var cutoutBottom = 0

    val view: View
        get() = root

    val panelWidth: Int
        get() = computePanelWidth()

    var isOpen: Boolean = false
        private set

    init {
        root.addView(
            panel,
            FrameLayout.LayoutParams(
                computePanelWidth(),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END,
            ),
        )
        updateLayoutForScreenWidth()
    }

    fun open(channel: Channel?, watchingStartAtSec: Long?) {
        if (isOpen) {
            showFor(channel, watchingStartAtSec)
            return
        }
        prepare(channel, watchingStartAtSec)
        isOpen = true
        panel.animate().cancel()
        if (root.visibility != View.VISIBLE) {
            panel.translationX = panelWidth.toFloat()
            root.visibility = View.VISIBLE
        }
        panel.animate()
            .translationX(0f)
            .setDuration(Motion.DRAWER_OPEN_MS)
            .setInterpolator(Motion.FLUID_OUT)
            .withLayer()
            .start()
        onVisibilityChanged(true)
    }

    /** 手机从右半屏往中间拉出面板的起手：把面板摆到右边界外、准备好内容，等待跟手推进 */
    fun beginPullOpen(channel: Channel?, watchingStartAtSec: Long?) {
        if (isOpen) return
        prepare(channel, watchingStartAtSec)
        panel.animate().cancel()
        panel.translationX = panelWidth.toFloat()
        root.visibility = View.VISIBLE
    }

    /** 跟手向左拉出进度：[openFraction] 0 = 完全收起，1 = 完全展开 */
    fun updatePullOpen(openFraction: Float) {
        if (isOpen || root.visibility != View.VISIBLE) return
        val clamped = openFraction.coerceIn(0f, 1f)
        panel.translationX = panelWidth * (1f - clamped)
    }

    /** 松手决定是否完成拉出；[commit] 为真从当前位置滑到展开，否则弹回屏幕外隐藏 */
    fun finishPullOpen(commit: Boolean) {
        if (isOpen || root.visibility != View.VISIBLE) return
        panel.animate().cancel()
        if (commit) {
            isOpen = true
            val remaining = if (panelWidth > 0) (panel.translationX / panelWidth.toFloat()) else 1f
            panel.animate()
                .translationX(0f)
                .setDuration(Motion.scaledDuration(Motion.DRAWER_OPEN_MS, remaining))
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .start()
            onVisibilityChanged(true)
        } else {
            catchupPanel.setVisible(false)
            val remaining = if (panelWidth > 0) (1f - panel.translationX / panelWidth.toFloat()) else 1f
            panel.animate()
                .translationX(panelWidth.toFloat())
                .setDuration(Motion.scaledDuration(Motion.DRAWER_SNAP_BACK_MS, remaining))
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .withEndAction {
                    if (!isOpen) root.visibility = View.GONE
                }
                .start()
        }
    }

    fun close(immediate: Boolean = false) {
        val wasOpen = isOpen
        isOpen = false
        resetSwipeGesture()
        catchupPanel.setVisible(false)
        panel.animate().cancel()
        if (immediate) {
            panel.translationX = panelWidth.toFloat()
            root.visibility = View.GONE
        } else if (root.visibility == View.VISIBLE) {
            val remaining = if (panelWidth > 0) (1f - panel.translationX / panelWidth.toFloat()) else 1f
            panel.animate()
                .translationX(panelWidth.toFloat())
                .setDuration(Motion.scaledDuration(Motion.DRAWER_CLOSE_MS, remaining))
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .withEndAction {
                    if (!isOpen) root.visibility = View.GONE
                }
                .start()
        }
        if (wasOpen) onVisibilityChanged(false)
    }

    fun destroy() {
        resetSwipeGesture()
        panel.animate().cancel()
        catchupPanel.destroy()
        isOpen = false
    }

    /**
     * 播放页真的换到别的台了（出画、外部拉起等）：面板开着就换成这个台的节目单。
     * 手机上点选回看时频道不变，这里自然什么都不做，列表状态由 [setWatchingCatchup] 更新。
     */
    fun setPlayingChannel(channel: Channel?) {
        val target = channel ?: return
        if (boundChannel?.pid == target.pid) return
        boundChannel = target
        if (isOpen) applyData()
    }

    /** 播放页正在回看的起点（服务器时间，秒）；普通直播传 null。面板开着时同步「回看中」标记 */
    fun setWatchingCatchup(startAtSec: Long?) {
        if (watchingStartAtSec == startAtSec) return
        watchingStartAtSec = startAtSec
        if (isOpen) applyData()
    }

    /** 回看节目单到了/变了：面板开着就就地刷新 */
    fun refresh() {
        if (isOpen) applyData()
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isOpen) return false
        if (event.action != KeyEvent.ACTION_DOWN) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_GUIDE -> {
                if (event.repeatCount == 0) {
                    root.playTvSound(SoundEffectConstants.CLICK)
                    close()
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                root.playTvSound(SoundEffectConstants.NAVIGATION_UP)
                catchupPanel.step(-1)
                return true
            }

            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                root.playTvSound(SoundEffectConstants.NAVIGATION_DOWN)
                catchupPanel.step(1)
                return true
            }

            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (event.repeatCount == 0) {
                    root.playTvSound(SoundEffectConstants.NAVIGATION_LEFT)
                    catchupPanel.stepDay(-1)
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.repeatCount == 0) {
                    root.playTvSound(SoundEffectConstants.NAVIGATION_RIGHT)
                    catchupPanel.stepDay(1)
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            -> {
                if (event.repeatCount == 0) {
                    root.playTvSound(SoundEffectConstants.CLICK)
                    catchupPanel.selectFocused()
                }
                return true
            }
        }
        return false
    }

    /**
     * 屏幕边缘的挖孔/刘海安全区。
     *
     * 面板贴着屏幕右边缘，横屏时挖孔可能压在上面；面板宽度不变，只把内边距往里让，
     * 左侧缩小预览和节目浮层都是按 [panelWidth] 从屏幕边缘算的，面板本身不能挪。
     */
    fun setCutoutInsets(right: Int, top: Int, bottom: Int) {
        if (right == cutoutRight && top == cutoutTop && bottom == cutoutBottom) return
        cutoutRight = right
        cutoutTop = top
        cutoutBottom = bottom
        applyPanelPadding()
    }

    private fun applyPanelPadding() {
        panel.setPadding(
            context.dp(PANEL_INNER_PADDING_DP),
            context.dp(PANEL_TOP_PADDING_DP) + cutoutTop,
            context.dp(PANEL_OUTER_PADDING_DP) + cutoutRight,
            context.dp(PANEL_BOTTOM_PADDING_DP) + cutoutBottom,
        )
    }

    /** 窗口尺寸变化（分屏、折叠屏展开、投屏分辨率切换）时按实际容器宽度重算面板和列表密度 */
    fun updateLayoutForScreenWidth(availableWidthPx: Int = 0) {
        val screenWidth = resolveContainerWidth(availableWidthPx)
        if (screenWidth == lastScreenWidth) return
        lastScreenWidth = screenWidth
        containerWidthPx = screenWidth
        val width = computePanelWidth()
        (panel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.width != width) {
                lp.width = width
                panel.layoutParams = lp
            }
        }
        catchupPanel.setCompact(isCompactPanel())
    }

    private fun prepare(channel: Channel?, watching: Long?) {
        boundChannel = channel
        watchingStartAtSec = watching
        updateLayoutForScreenWidth()
        catchupPanel.setVisible(true)
        applyData()
    }

    private fun showFor(channel: Channel?, watching: Long?) {
        boundChannel = channel
        watchingStartAtSec = watching
        applyData()
    }

    /**
     * 「节目单」页的数据：取缓存；过期就经 CatchupGuides 后台拉一份，
     * 到了由播放页的 onUpdated 回调进来（[refresh]）。
     */
    private fun applyData() {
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
            guide != null -> catchupPanel.setData(channel.pid, channel.name, guide, watchingStartAtSec)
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

    private fun resolveContainerWidth(availableWidthPx: Int = 0): Int =
        availableWidthPx.takeIf { it > 0 }
            ?: (root.parent as? View)?.width?.takeIf { it > 0 }
            ?: containerWidthPx.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels

    private fun computePanelWidth(): Int =
        (containerWidthPx * PANEL_WIDTH_RATIO).toInt().coerceAtLeast(context.dp(MIN_PANEL_WIDTH_DP))

    private fun isCompactPanel(): Boolean = computePanelWidth() < context.dp(COMPACT_PANEL_THRESHOLD_DP)

    private companion object {
        /** 和左侧选台栏同宽（约 35.5%），画面缩到另一侧时两边对称 */
        private const val PANEL_WIDTH_RATIO = 0.355f
        private const val MIN_PANEL_WIDTH_DP = 216
        private const val COMPACT_PANEL_THRESHOLD_DP = 310
        private const val PANEL_OUTER_PADDING_DP = 18
        private const val PANEL_INNER_PADDING_DP = 6
        private const val PANEL_TOP_PADDING_DP = 18
        private const val PANEL_BOTTOM_PADDING_DP = 10

        private const val SWIPE_DOMINANCE = 1.5f
        private const val CLOSE_DRAG_FRACTION = 0.25f
        /** 甩手收起速度阈值（dp/s），按屏幕密度换算 */
        private const val CLOSE_FLING_VELOCITY_DP = 280f
        private const val PANEL_EDGE_DIVIDER_COLOR = 0x1FFFFFFF
    }
}
