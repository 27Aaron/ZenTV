package com.zentv.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
 * 统一封装屏幕绝对坐标（rawX/rawY）横滑收起、跟手拉出、按屏幕宽度算面板尺寸与紧凑档、
 * 按剩余距离缩放收尾动画时长、以及暗场 1px 内侧分隔线。
 */
internal class EdgeDrawerPanel(
    private val context: Context,
    private val edge: Edge,
    private val onRequestClose: () -> Unit,
    private val onDragProgress: (Float) -> Unit,
    private val onDragCanceled: () -> Unit,
) {
    enum class Edge {
        START,
        END,
    }

    private val closedSign: Float = if (edge == Edge.START) -1f else 1f
    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private var containerWidthPx: Int = context.resources.displayMetrics.widthPixels
    private var lastScreenWidth: Int = -1
    private var resetSwipeGesture: () -> Unit = {}

    /** 由外层宿主（ChannelDrawer / GuidePanel）维护真实开关状态 */
    var isOpen: Boolean = false

    val root: FrameLayout = object : FrameLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (!isOpen) return false
            return super.dispatchTouchEvent(ev)
        }
    }.apply {
        setBackgroundColor(Color.TRANSPARENT)
        visibility = View.GONE
        isClickable = true
        setOnClickListener { onRequestClose() }
    }

    val panel: LinearLayout = object : LinearLayout(context) {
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
        private val edgeDividerPaint = Paint().apply { color = PANEL_EDGE_DIVIDER_COLOR }

        init {
            resetSwipeGesture = { endGesture() }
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
                if (isOpen && translationX != 0f) snapBack()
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
                    if (!decided) {
                        val dx = ev.rawX - downX
                        val dy = ev.rawY - downY
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            decided = true
                            swiping = dx * closedSign > 0f && abs(dx) > abs(dy) * SWIPE_DOMINANCE
                            if (swiping) {
                                translationX = clampTranslation(startTranslation + dx, width.toFloat())
                                reportDrag()
                                return true
                            }
                        }
                    }
                    if (swiping) return true
                }
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!swiping) return super.onTouchEvent(ev)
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

        private fun clampTranslation(raw: Float, w: Float): Float =
            if (edge == Edge.START) raw.coerceIn(-w, 0f) else raw.coerceIn(0f, w)

        private fun reportDrag() {
            val w = width
            if (w <= 0) return
            val progress = (translationX * closedSign / w).coerceIn(0f, 1f)
            val crossed = progress >= CLOSE_DRAG_FRACTION
            if (crossed != crossedCloseThreshold) {
                crossedCloseThreshold = crossed
                if (crossed) hapticTick()
            }
            onDragProgress(progress)
        }

        private fun snapBack() {
            val remaining = if (width > 0) (translationX * closedSign / width.toFloat()) else 1f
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
    }.apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.BLACK)
        isClickable = true
    }

    init {
        root.addView(
            panel,
            FrameLayout.LayoutParams(
                computePanelWidth(),
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (edge == Edge.START) Gravity.START else Gravity.END,
            ),
        )
    }

    val panelWidth: Int
        get() = computePanelWidth()

    fun isCompactPanel(): Boolean = computePanelWidth() < context.dp(COMPACT_PANEL_THRESHOLD_DP)

    /** 窗口尺寸变化（分屏、折叠屏展开、投屏分辨率切换）时重算面板宽度；宽度变化时返回 true */
    fun updateLayoutForScreenWidth(availableWidthPx: Int = 0): Boolean {
        val screenWidth = resolveContainerWidth(availableWidthPx)
        if (screenWidth == lastScreenWidth) return false
        lastScreenWidth = screenWidth
        containerWidthPx = screenWidth
        val width = computePanelWidth()
        (panel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.width != width) {
                lp.width = width
                panel.layoutParams = lp
            }
        }
        return true
    }

    fun animateOpen() {
        isOpen = true
        panel.animate().cancel()
        if (root.visibility != View.VISIBLE) {
            panel.translationX = closedTranslationX()
            root.visibility = View.VISIBLE
        }
        panel.animate()
            .translationX(0f)
            .setDuration(Motion.DRAWER_OPEN_MS)
            .setInterpolator(Motion.FLUID_OUT)
            .withLayer()
            .start()
    }

    fun beginPullOpen() {
        panel.animate().cancel()
        panel.translationX = closedTranslationX()
        root.visibility = View.VISIBLE
    }

    fun updatePullOpen(openFraction: Float) {
        if (isOpen || root.visibility != View.VISIBLE) return
        val clamped = openFraction.coerceIn(0f, 1f)
        panel.translationX = closedTranslationX() * (1f - clamped)
    }

    fun finishPullOpen(commit: Boolean) {
        panel.animate().cancel()
        val w = panelWidth
        if (commit) {
            isOpen = true
            val remaining = if (w > 0) (panel.translationX * closedSign / w.toFloat()) else 1f
            panel.animate()
                .translationX(0f)
                .setDuration(Motion.scaledDuration(Motion.DRAWER_OPEN_MS, remaining))
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .start()
        } else {
            val remaining = if (w > 0) (1f - panel.translationX * closedSign / w.toFloat()) else 1f
            panel.animate()
                .translationX(closedTranslationX())
                .setDuration(Motion.scaledDuration(Motion.DRAWER_SNAP_BACK_MS, remaining))
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .withEndAction {
                    if (!isOpen) root.visibility = View.GONE
                }
                .start()
        }
    }

    fun animateClose(immediate: Boolean) {
        isOpen = false
        resetSwipeGesture()
        panel.animate().cancel()
        if (immediate) {
            panel.translationX = closedTranslationX()
            root.visibility = View.GONE
        } else if (root.visibility == View.VISIBLE) {
            val w = panelWidth
            val remaining = if (w > 0) (1f - panel.translationX * closedSign / w.toFloat()) else 1f
            panel.animate()
                .translationX(closedTranslationX())
                .setDuration(Motion.scaledDuration(Motion.DRAWER_CLOSE_MS, remaining))
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .withEndAction {
                    if (!isOpen) root.visibility = View.GONE
                }
                .start()
        }
    }

    fun destroy() {
        resetSwipeGesture()
        panel.animate().cancel()
        isOpen = false
    }

    private fun closedTranslationX(): Float = closedSign * panelWidth.toFloat()

    private fun resolveContainerWidth(availableWidthPx: Int = 0): Int =
        availableWidthPx.takeIf { it > 0 }
            ?: (root.parent as? View)?.width?.takeIf { it > 0 }
            ?: containerWidthPx.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels

    private fun computePanelWidth(): Int =
        (containerWidthPx * PANEL_WIDTH_RATIO).toInt().coerceAtLeast(context.dp(MIN_PANEL_WIDTH_DP))

    private companion object {
        /** 面板宽度占比（约 35.5%），左右两侧栏对称 */
        const val PANEL_WIDTH_RATIO = 0.355f
        const val MIN_PANEL_WIDTH_DP = 216
        const val COMPACT_PANEL_THRESHOLD_DP = 310
        /** 横滑收起：纵向位移是横向的 1.5 倍以上就归内部滚轮/列表，不拦 */
        const val SWIPE_DOMINANCE = 1.5f
        /** 拖过面板宽度的四分之一，或者甩得够快，就收起 */
        const val CLOSE_DRAG_FRACTION = 0.25f
        /** 甩手收起速度阈值（dp/s），按屏幕密度换算 */
        const val CLOSE_FLING_VELOCITY_DP = 280f
        const val PANEL_EDGE_DIVIDER_COLOR = 0x1FFFFFFF
    }
}
