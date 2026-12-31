package com.zentv.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.abs

/**
 * 左侧选台栏（[ChannelDrawer]）与右侧节目单面板（[GuidePanel]）共用的边缘滑出容器：
 * 直接继承 [FrameLayout]，统一托管屏幕绝对坐标（rawX/rawY）横滑收起、跟手拉出、按屏幕宽度算面板尺寸、
 * 镜像异形屏挖孔内边距、按剩余距离缩放收尾动画时长、可见性回调以及暗场 1px 内侧分隔线。
 */
@SuppressLint("ViewConstructor")
internal class EdgeDrawerPanel(
    context: Context,
    private val edge: Edge,
    private val onRequestClose: () -> Unit,
    private val onVisibilityChanged: (Boolean) -> Unit,
    private val onDragProgress: (Float) -> Unit,
    private val onDragCanceled: () -> Unit,
    /** 面板内子视图是否优先消费本次横向滑动（如节目单按天横滑）；返回真时抽屉让出本次手势不抢收起 */
    private val shouldYieldHorizontalSwipe: (rawX: Float, rawY: Float, dx: Float) -> Boolean = { _, _, _ -> false },
) : FrameLayout(context) {

    enum class Edge {
        START,
        END,
    }

    private val isTvDevice: Boolean = context.isTv()
    private val closedSign: Float = if (edge == Edge.START) -1f else 1f
    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val contentParallaxPx: Float = context.dp(Spacing.MOTION_PANEL_PARALLAX).toFloat()
    private var containerWidthPx: Int = context.resources.displayMetrics.widthPixels
    private var lastScreenWidth: Int = -1
    private var cutoutTop = 0
    private var cutoutBottom = 0

    var outerCutoutPx: Int = 0
        private set

    var isOpen: Boolean = false
        private set

    val panel: LinearLayout
        get() = contentView

    val panelWidth: Int
        get() = computePanelWidth()

    val horizontalPaddingPx: Int
        get() = contentView.paddingLeft + contentView.paddingRight

    private val contentView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    private val panelView: PanelView = PanelView().apply {
        setBackgroundColor(OklchTheme.palette.drawerBg)
        isClickable = true
        addView(
            contentView,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        visibility = View.GONE
        isClickable = true
        setOnClickListener { onRequestClose() }
        applyPanelPadding()
        addView(
            panelView,
            LayoutParams(
                computePanelWidth(),
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (edge == Edge.START) Gravity.START else Gravity.END,
            ),
        )
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!isOpen) return false
        return super.dispatchTouchEvent(ev)
    }

    fun isCompactPanel(): Boolean {
        val widthCompact = isCompactWidth(computePanelWidth(), outerCutoutPx, context.dp(COMPACT_PANEL_THRESHOLD_DP))
        if (widthCompact || isTvDevice) return widthCompact
        val viewportH = (height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels) - cutoutTop - cutoutBottom
        return viewportH < context.dp(COMPACT_SCREEN_HEIGHT_THRESHOLD_DP)
    }

    /** 贴屏幕外缘的挖孔/刘海安全区（不改 [panelWidth]，避免影响停靠预览与浮层定位）；变化时返回 true */
    fun setEdgeCutoutInsets(outer: Int, top: Int, bottom: Int): Boolean {
        if (outer == outerCutoutPx && top == cutoutTop && bottom == cutoutBottom) return false
        outerCutoutPx = outer
        cutoutTop = top
        cutoutBottom = bottom
        applyPanelPadding()
        return true
    }

    private fun applyPanelPadding() {
        val hPadDp = if (isTvDevice) Spacing.PANEL_H_TV else Spacing.PANEL_H_PHONE
        val topDp = if (isTvDevice) Spacing.PANEL_TOP_TV else Spacing.PANEL_TOP_PHONE
        val bottomDp = if (isTvDevice) Spacing.PANEL_BOTTOM_TV else Spacing.PANEL_BOTTOM_PHONE
        val inner = context.dp(hPadDp)
        val outer = inner + outerCutoutPx
        contentView.setPadding(
            if (edge == Edge.START) outer else inner,
            context.dp(topDp) + cutoutTop,
            if (edge == Edge.START) inner else outer,
            context.dp(bottomDp) + cutoutBottom,
        )
    }

    /** 窗口尺寸变化（分屏、折叠屏展开、投屏分辨率切换）时重算面板宽度；宽度变化时返回 true */
    fun updateLayoutForScreenWidth(availableWidthPx: Int = 0): Boolean {
        val screenWidth = resolveContainerWidth(availableWidthPx)
        if (screenWidth == lastScreenWidth) return false
        lastScreenWidth = screenWidth
        containerWidthPx = screenWidth
        val width = computePanelWidth()
        (panelView.layoutParams as? LayoutParams)?.let { lp ->
            if (lp.width != width) {
                lp.width = width
                panelView.layoutParams = lp
            }
        }
        return true
    }

    fun animateOpen() {
        val wasOpen = isOpen
        val startingFromClosed = visibility != View.VISIBLE
        isOpen = true
        if (startingFromClosed) {
            panelView.translationX = closedTranslationX()
            contentView.animate().cancel()
            contentView.translationX = closedSign * contentParallaxPx
            visibility = View.VISIBLE
        }
        val useParallax = startingFromClosed || contentView.translationX != 0f
        slidePanelTo(0f, Motion.DRAWER_OPEN_MS, useLayer = !useParallax)
        if (useParallax) {
            settleContentParallax(Motion.DRAWER_OPEN_MS + PARALLAX_TAIL_MS)
        }
        if (!wasOpen) onVisibilityChanged(true)
    }

    fun beginPullOpen() {
        panelView.animate().cancel()
        contentView.animate().cancel()
        panelView.translationX = closedTranslationX()
        contentView.translationX = closedSign * contentParallaxPx
        visibility = View.VISIBLE
    }

    fun updatePullOpen(openFraction: Float) {
        if (isOpen || visibility != View.VISIBLE) return
        val clamped = openFraction.coerceIn(0f, 1f)
        panelView.translationX = closedTranslationX() * (1f - clamped)
        contentView.translationX = closedSign * contentParallaxPx * (1f - clamped)
    }

    fun finishPullOpen(commit: Boolean) {
        if (commit) {
            isOpen = true
            val remaining = remainingFractionTo(0f)
            slidePanelTo(0f, Motion.DRAWER_OPEN_MS, useLayer = false)
            settleContentParallax(Motion.scaledDuration(Motion.DRAWER_OPEN_MS + PARALLAX_TAIL_MS, remaining))
            onVisibilityChanged(true)
        } else {
            resetContentParallax()
            slidePanelTo(closedTranslationX(), Motion.DRAWER_SNAP_BACK_MS, hideOnEnd = true)
        }
    }

    fun animateClose(immediate: Boolean) {
        val wasOpen = isOpen
        isOpen = false
        panelView.endGesture()
        panelView.animate().cancel()
        resetContentParallax()
        if (immediate) {
            panelView.translationX = closedTranslationX()
            visibility = View.GONE
        } else if (visibility == View.VISIBLE) {
            slidePanelTo(closedTranslationX(), Motion.DRAWER_CLOSE_MS, hideOnEnd = true)
        }
        if (wasOpen) onVisibilityChanged(false)
    }

    fun destroy() {
        panelView.endGesture()
        panelView.animate().cancel()
        resetContentParallax()
        isOpen = false
    }

    fun applyTheme(palette: ThemePalette) {
        panelView.applyTheme(palette)
    }

    private fun remainingFractionTo(targetX: Float): Float {
        val w = panelWidth.toFloat()
        return if (w > 0f) (abs(targetX - panelView.translationX) / w).coerceIn(0f, 1f) else 1f
    }

    private fun slidePanelTo(
        targetX: Float,
        baseMs: Long,
        hideOnEnd: Boolean = false,
        useLayer: Boolean = true,
    ) {
        panelView.animate().cancel()
        val remaining = remainingFractionTo(targetX)
        val endAction = if (hideOnEnd) {
            Runnable { if (!isOpen) visibility = View.GONE }
        } else {
            null
        }
        val anim = panelView.animate()
            .translationX(targetX)
            .setDuration(Motion.scaledDuration(baseMs, remaining))
            .setInterpolator(Motion.FLUID_OUT)
            .withEndAction(endAction)
        if (useLayer) anim.withLayer()
        anim.start()
    }

    /** 面板展开时让内部文字/列表略晚 50ms 落位，借单层 GPU 纹理做出轻盈的层次跟随，避免外层 FBO 逐帧重绘 */
    private fun settleContentParallax(durationMs: Long) {
        contentView.animate().cancel()
        if (contentView.translationX == 0f) return
        contentView.animate()
            .translationX(0f)
            .setDuration(durationMs)
            .setInterpolator(Motion.FLUID_OUT)
            .withLayer()
            .start()
    }

    private fun resetContentParallax() {
        contentView.animate().cancel()
        if (contentView.translationX != 0f) contentView.translationX = 0f
    }

    private fun closedTranslationX(): Float = closedSign * panelWidth.toFloat()

    private fun resolveContainerWidth(availableWidthPx: Int = 0): Int =
        availableWidthPx.takeIf { it > 0 }
            ?: (parent as? View)?.width?.takeIf { it > 0 }
            ?: containerWidthPx.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels

    private fun computePanelWidth(): Int {
        val ratio = if (isTvDevice) TV_PANEL_WIDTH_RATIO else PANEL_WIDTH_RATIO
        return (containerWidthPx * ratio).toInt().coerceAtLeast(context.dp(MIN_PANEL_WIDTH_DP))
    }

    private inner class PanelView : FrameLayout(context) {
        /**
         * 手势坐标一律用屏幕坐标（rawX/rawY）：面板自己会跟着手指横向移动，
         * MotionEvent 的 x 是相对面板的，每移动一次下一次事件的 x 就反向抵消一段，
         * 直接拿它算位移会让面板原地来回抖。
         */
        private var downX = 0f
        private var downY = 0f
        private var startTranslation = 0f
        private var decided = false
        private var swiping = false
        private var crossedCloseThreshold = false
        private var tracker: VelocityTracker? = null
        private var dividerPulseAnimator: ValueAnimator? = null
        private val edgeDividerPaint = Paint().apply { alpha = OklchTheme.palette.drawerDividerBaseAlpha }

        fun applyTheme(palette: ThemePalette) {
            setBackgroundColor(palette.drawerBg)
            rebuildDividerShader(height, palette)
            if (dividerPulseAnimator?.isRunning != true) {
                edgeDividerPaint.alpha = palette.drawerDividerBaseAlpha
            }
            invalidate()
        }

        private fun rebuildDividerShader(h: Int, palette: ThemePalette) {
            edgeDividerPaint.shader = if (h > 0) {
                val transparent = palette.drawerDividerRgb and 0x00FFFFFF
                val opaque = transparent or -0x1000000
                LinearGradient(
                    0f,
                    0f,
                    0f,
                    h.toFloat(),
                    intArrayOf(transparent, opaque, opaque, transparent),
                    EDGE_DIVIDER_STOPS,
                    Shader.TileMode.CLAMP,
                )
            } else {
                null
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            rebuildDividerShader(h, OklchTheme.palette)
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            val wasSwiping = swiping
            val handled = super.dispatchTouchEvent(ev)
            if (!wasSwiping &&
                !swiping &&
                (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL)
            ) {
                endGesture()
                // 滑入/回弹动画可能在 ACTION_DOWN 时被取消在半路：没进入横向滑动的
                // 手势（点击、纵向滚动，即使子列表调了 requestDisallowInterceptTouchEvent）
                // 结束时把面板送回展开位，别让它一直歪着
                if (isOpen && translationX != 0f) {
                    slidePanelTo(0f, Motion.DRAWER_SNAP_BACK_MS, useLayer = contentView.translationX == 0f)
                }
                if (isOpen && contentView.translationX != 0f) {
                    settleContentParallax(Motion.DRAWER_SNAP_BACK_MS)
                }
            }
            return handled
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
                    if (maybeStartSwipe(ev)) return true
                }
            }
            return false
        }

        private fun maybeStartSwipe(ev: MotionEvent): Boolean {
            if (swiping) return true
            if (decided) return false
            val dx = ev.rawX - downX
            val dy = ev.rawY - downY
            if (abs(dx) <= touchSlop && abs(dy) <= touchSlop) return false
            decided = true
            swiping = dx * closedSign > 0f &&
                abs(dx) > abs(dy) * SWIPE_DOMINANCE &&
                !shouldYieldHorizontalSwipe(downX, downY, dx)
            if (swiping) {
                resetContentParallax()
                translationX = clampTranslation(startTranslation + dx, width.toFloat())
                reportDrag()
            }
            return swiping
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!swiping) {
                if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    track(ev)
                    if (maybeStartSwipe(ev)) return true
                }
                return super.onTouchEvent(ev)
            }
            track(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    translationX = clampTranslation(startTranslation + (ev.rawX - downX), width.toFloat())
                    reportDrag()
                }

                MotionEvent.ACTION_UP -> {
                    tracker?.computeCurrentVelocity(1000)
                    val velocityX = tracker?.xVelocity ?: 0f
                    val draggedFar = translationX * closedSign >= width * CLOSE_DRAG_FRACTION
                    val flingThresholdPx = CLOSE_FLING_VELOCITY_DP * resources.displayMetrics.density
                    if (draggedFar || velocityX * closedSign >= flingThresholdPx) {
                        onRequestClose()
                    } else {
                        onDragCanceled()
                        slidePanelTo(0f, Motion.DRAWER_SNAP_BACK_MS)
                    }
                    endGesture()
                }

                MotionEvent.ACTION_CANCEL -> {
                    onDragCanceled()
                    slidePanelTo(0f, Motion.DRAWER_SNAP_BACK_MS)
                    endGesture()
                }
            }
            return true
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            // 暗场景/黑边下给纯黑面板内侧补一条 1px 极淡分隔线，保持视觉边界清晰
            if (width > 0 && height > 0) {
                if (edge == Edge.START) {
                    canvas.drawRect(width - 1f, 0f, width.toFloat(), height.toFloat(), edgeDividerPaint)
                } else {
                    canvas.drawRect(0f, 0f, 1f, height.toFloat(), edgeDividerPaint)
                }
            }
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            cancelDividerPulse()
        }

        fun endGesture() {
            swiping = false
            decided = false
            crossedCloseThreshold = false
            cancelDividerPulse()
            recycleTracker()
        }

        private fun clampTranslation(raw: Float, w: Float): Float =
            if (edge == Edge.START) raw.coerceIn(-w, 0f) else raw.coerceIn(0f, w)

        private fun reportDrag() {
            val w = width
            if (w <= 0) return
            val progress = (translationX * closedSign / w).coerceIn(0f, 1f)
            val crossed = progress >= CLOSE_DRAG_FRACTION
            if (crossed != crossedCloseThreshold) {
                crossedCloseThreshold = crossed
                if (crossed) {
                    hapticTick()
                    pulseDividerGlow()
                }
            }
            onDragProgress(progress)
        }

        /** 拖过收起阈值线时让内侧 1px 羽化分隔线轻闪一次，与轻触觉同步给出松手即关的信号 */
        private fun pulseDividerGlow() {
            val palette = OklchTheme.palette
            dividerPulseAnimator?.cancel()
            dividerPulseAnimator = ValueAnimator.ofInt(
                palette.drawerDividerBaseAlpha,
                palette.drawerDividerPeakAlpha,
                palette.drawerDividerBaseAlpha,
            ).apply {
                duration = DIVIDER_PULSE_MS
                interpolator = Motion.FLUID_OUT
                addUpdateListener { a ->
                    edgeDividerPaint.alpha = a.animatedValue as Int
                    invalidate()
                }
                start()
            }
        }

        private fun cancelDividerPulse() {
            dividerPulseAnimator?.cancel()
            dividerPulseAnimator = null
            val baseAlpha = OklchTheme.palette.drawerDividerBaseAlpha
            if (edgeDividerPaint.alpha != baseAlpha) {
                edgeDividerPaint.alpha = baseAlpha
                invalidate()
            }
        }

        private fun recycleTracker() {
            tracker?.recycle()
            tracker = null
        }

        /**
         * 速度也要按屏幕坐标喂给 VelocityTracker：面板跟着手指走，
         * 手指在面板内的相对位置整段手势几乎不变，用相对坐标算出来的速度接近 0，
         * 「甩一下就收起」就失效了。
         */
        private fun track(ev: MotionEvent) {
            val t = tracker ?: return
            val dx = ev.rawX - ev.x
            val dy = ev.rawY - ev.y
            ev.offsetLocation(dx, dy)
            t.addMovement(ev)
            ev.offsetLocation(-dx, -dy)
        }
    }

    internal companion object {
        fun isCompactWidth(panelWidthPx: Int, outerCutoutPx: Int, thresholdPx: Int): Boolean =
            panelWidthPx - outerCutoutPx < thresholdPx

        /** 面板宽度占比：手机与电视统一按黄金分割（左侧 38.2% : 右侧 61.8%），左右两侧栏对称 */
        private const val PANEL_WIDTH_RATIO = 0.382f
        private const val TV_PANEL_WIDTH_RATIO = 0.382f
        private const val MIN_PANEL_WIDTH_DP = 216
        private const val COMPACT_PANEL_THRESHOLD_DP = 310
        /** 非电视设备横屏可用高度低于 460dp（典型 20:9 手机 ~360–430dp）自动进紧凑密度，平板与 TV 不受影响 */
        private const val COMPACT_SCREEN_HEIGHT_THRESHOLD_DP = 460
        /** 横滑收起：纵向位移是横向的 1.5 倍以上就归内部滚轮/列表，不拦 */
        private const val SWIPE_DOMINANCE = 1.5f
        /** 拖过面板宽度的四分之一，或者甩得够快，就收起 */
        private const val CLOSE_DRAG_FRACTION = 0.25f
        /** 甩手收起速度阈值（dp/s），按屏幕密度换算 */
        private const val CLOSE_FLING_VELOCITY_DP = 280f
        /** 面板展开时内部内容的微视差拖尾时长 */
        private const val PARALLAX_TAIL_MS = 50L
        /** 侧栏内侧 1px 纵向羽化分隔线脉冲时长与停靠点 */
        private const val DIVIDER_PULSE_MS = 180L
        private val EDGE_DIVIDER_STOPS = floatArrayOf(0f, 0.12f, 0.88f, 1f)
    }
}
