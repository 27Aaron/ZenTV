package com.zentv.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

/**
 * 多段缓动羽化遮罩：只在纵向高度变化时重建 [LinearGradient]，绘制期零分配，
 * 末端导数趋近于 0，融进亮色天空或暗色夜景时都没有生硬的边界线。
 */
internal class FeatheredScrimDrawable(
    private val colors: IntArray,
    private val stops: FloatArray,
    private val topToBottom: Boolean,
) : Drawable() {
    private val paint = Paint(Paint.DITHER_FLAG)
    private var lastTop = Int.MIN_VALUE
    private var lastBottom = Int.MIN_VALUE

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val h = bounds.height().toFloat()
        if (h <= 0f) {
            paint.shader = null
            lastTop = Int.MIN_VALUE
            lastBottom = Int.MIN_VALUE
            return
        }
        // 纵向渐变与宽度无关：面板横向停靠/归位时跳过无意义的 LinearGradient 重建
        if (bounds.top == lastTop && bounds.bottom == lastBottom && paint.shader != null) return
        lastTop = bounds.top
        lastBottom = bounds.bottom
        val y0 = if (topToBottom) bounds.top.toFloat() else bounds.bottom.toFloat()
        val y1 = if (topToBottom) bounds.bottom.toFloat() else bounds.top.toFloat()
        paint.shader = LinearGradient(0f, y0, 0f, y1, colors, stops, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        if (paint.shader != null) canvas.drawRect(bounds, paint)
    }

    override fun setAlpha(alpha: Int) {
        if (paint.alpha == alpha) return
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        if (paint.colorFilter == colorFilter) return
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    // getOpacity 从 API 29 起废弃，但仍是抽象方法，不实现编不过；没有替代写法，replaceWith 留空
    @Deprecated("Deprecated in Java", replaceWith = ReplaceWith(""))
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 手机全屏顶栏左上角极简三横线菜单图标（☰）：带淡淡暗影，亮暗画面下均锐利清晰 */
internal class MenuIconView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val lineStroke = (1.8f * density).coerceAtLeast(2.2f)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MENU_ICON_SHADOW_COLOR
        style = Paint.Style.STROKE
        strokeWidth = lineStroke + 2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = lineStroke
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val pad = shadowPaint.strokeWidth / 2f
        val x1 = (w - pad).coerceAtLeast(pad)
        val yMid = h / 2f
        val yBot = (h - pad).coerceAtLeast(pad)
        // 底部一条略短（78%），视觉更精致轻盈
        val x1Short = pad + (x1 - pad) * 0.78f
        canvas.drawLine(pad, pad, x1, pad, shadowPaint)
        canvas.drawLine(pad, yMid, x1, yMid, shadowPaint)
        canvas.drawLine(pad, yBot, x1Short, yBot, shadowPaint)
        canvas.drawLine(pad, pad, x1, pad, linePaint)
        canvas.drawLine(pad, yMid, x1, yMid, linePaint)
        canvas.drawLine(pad, yBot, x1Short, yBot, linePaint)
    }

    private companion object {
        const val MENU_ICON_SHADOW_COLOR = 0x59000000
    }
}

/**
 * 极简央视红圆角细进度条 + 白圈红圆球（onDraw 零分配）。
 * 圆球平时 5dp 标在当前实际位置；seek（回看进度）模式里平滑放大至 7.5dp 并挪到目标时刻。
 */
internal class ProgramProgressBar(context: Context) : View(context) {
    private var progress: Float = 0f
    private var targetProgress: Float = 0f
    private var animator: ValueAnimator? = null

    /** seek 中圆球的位置（0f..1f）；null = 跟着实际进度走 */
    private var seekThumbFraction: Float? = null
    private var idleThumbVisible: Boolean = true
    private var seekable: Boolean = false
    private val rect = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TRACK_COLOR
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FILL_COLOR
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FILL_COLOR
        style = Paint.Style.FILL
    }
    private val thumbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = THUMB_RING_COLOR
        style = Paint.Style.STROKE
        strokeWidth = context.dp(THUMB_RING_DP).toFloat()
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = THUMB_SHADOW_COLOR
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1).toFloat()
    }
    private val idleThumbRadius = context.dp(THUMB_RADIUS_DP).toFloat()
    private val seekThumbRadius = SEEK_THUMB_RADIUS_DP * resources.displayMetrics.density
    private var currentThumbRadius = idleThumbRadius
    private var thumbAnimator: ValueAnimator? = null

    fun setTrackColor(color: Int) {
        if (trackPaint.color == color) return
        trackPaint.color = color
        invalidate()
    }

    fun setIdleThumbVisible(visible: Boolean) {
        if (idleThumbVisible == visible) return
        idleThumbVisible = visible
        invalidate()
    }

    /** 当前节目能否回看：不可回看的节目不画圆球，直观区分 */
    fun setSeekable(value: Boolean) {
        if (seekable == value) return
        seekable = value
        invalidate()
    }

    /** 非空：seek 中，圆球挪到 [fraction] 并平滑放大；null：圆球弹回实际位置、恢复小号 */
    fun setSeekPreview(fraction: Float?) {
        val wasPreview = seekThumbFraction != null
        val isPreview = fraction != null
        seekThumbFraction = fraction
        if (wasPreview != isPreview) {
            animateThumbRadius(if (isPreview) seekThumbRadius else idleThumbRadius)
        }
        invalidate()
    }

    private fun animateThumbRadius(target: Float) {
        thumbAnimator?.cancel()
        if (currentThumbRadius == target) return
        thumbAnimator = ValueAnimator.ofFloat(currentThumbRadius, target).apply {
            duration = Motion.INDICATOR_FADE_MS
            interpolator = Motion.FLUID_SPRING
            addUpdateListener { anim ->
                currentThumbRadius = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** 提交 seek 后圆球是否还钉在提交处（见 [setSeekPreview]） */
    val hasSeekPreview: Boolean
        get() = seekThumbFraction != null

    fun setProgress(value: Float, animate: Boolean = false) {
        val clamped = value.coerceIn(0f, 1f)
        if (clamped == targetProgress && animator?.isRunning == true) return
        targetProgress = clamped
        animator?.cancel()
        if (!animate || clamped == progress) {
            progress = clamped
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(progress, clamped).apply {
            duration = Motion.PROGRESS_SMOOTH_MS
            interpolator = Motion.FLUID_OUT
            addUpdateListener { anim ->
                progress = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun cancelAnimation() {
        animator?.cancel()
        animator = null
        thumbAnimator?.cancel()
        thumbAnimator = null
        currentThumbRadius = if (seekThumbFraction != null) seekThumbRadius else idleThumbRadius
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = h / 2f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)
        // 红色进度条始终保留当前真实播放进度；拖动/快进时只移动圆球，一眼看清相对直播的偏移
        if (progress > 0f) {
            val fillWidth = (w * progress).coerceAtLeast(h).coerceAtMost(w)
            rect.set(0f, 0f, fillWidth, h)
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
        }
        // 仅支持回看的节目显示圆球（停靠预览态隐藏）；红心白圈+细暗描边，seek 时平滑放大至 7.5dp 更易定位
        val preview = seekThumbFraction
        if (preview != null || (seekable && idleThumbVisible)) {
            val thumbFraction = preview ?: progress
            val r = currentThumbRadius
            val cy = h / 2f
            val cx = (w * thumbFraction).coerceIn(r, (w - r).coerceAtLeast(r))
            canvas.drawCircle(cx, cy, r, thumbPaint)
            canvas.drawCircle(cx, cy, r - thumbRingPaint.strokeWidth / 2f, thumbRingPaint)
            canvas.drawCircle(cx, cy, r + thumbShadowPaint.strokeWidth / 2f, thumbShadowPaint)
        }
    }

    private companion object {
        const val TRACK_COLOR = 0x4DFFFFFF
        const val FILL_COLOR = 0xFFFF4D4F.toInt()
        const val THUMB_RADIUS_DP = 5
        const val SEEK_THUMB_RADIUS_DP = 7.5f
        const val THUMB_RING_DP = 2
        const val THUMB_RING_COLOR = 0xFFFFFFFF.toInt()
        const val THUMB_SHADOW_COLOR = 0x4D000000
    }
}
