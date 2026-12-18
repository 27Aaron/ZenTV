package com.zentv.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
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
import kotlin.math.abs
import kotlin.math.roundToInt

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
 * 圆球平时 5dp 标在当前实际位置；seek（回看进度）模式里轨道轻微加粗、圆球放大带柔和光晕并丝滑跟随，
 * 鲜红进度跟随目标位置，半透明浅红与细白刻线保留真实播放点，一眼看清偏移距离。
 */
internal class ProgramProgressBar(context: Context) : View(context) {
    private var progress: Float = 0f
    private var targetProgress: Float = 0f
    private var animator: ValueAnimator? = null

    /** seek 逻辑目标位置（0f..1f）；null = 已退出 seek 预览 */
    private var seekThumbFraction: Float? = null

    /**
     * 正在播出的节目处于回看态时的真实直播进度（0f..1f）；null = 普通直播或已播完的往期节目。
     * 常驻保留半透明浅红与白色竖线，让用户随时看清节目真实直播进度。
     */
    private var liveProgress: Float? = null

    /** seek 绘制位置：按键/取消时通过 [seekPosAnimator] 平滑插值，触摸拖动时 1:1 瞬时跟随 */
    private var displayedSeekFraction: Float = 0f
    private var seekReturning: Boolean = false
    private var seekPosAnimator: ValueAnimator? = null

    /** seek 强调度（0 = 静息态，1 = 定位态）：同步驱动圆球放大、光晕显现与轨道轻微加粗 */
    private var seekEmphasis: Float = 0f
    private var targetSeekEmphasis: Float = 0f
    private var emphasisAnimator: ValueAnimator? = null

    private var idleThumbVisible: Boolean = true
    private var seekable: Boolean = false
    private val rect = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TRACK_COLOR
        style = Paint.Style.FILL
    }
    private val ghostFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = GHOST_FILL_COLOR
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FILL_COLOR
        style = Paint.Style.FILL
    }
    private val originTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ORIGIN_TICK_COLOR
        style = Paint.Style.FILL
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
    private val density = resources.displayMetrics.density
    private val baseBarHalfHeight = BAR_HEIGHT_DP * density / 2f
    private val idleThumbRadius = context.dp(THUMB_RADIUS_DP).toFloat()
    private val seekThumbRadius = SEEK_THUMB_RADIUS_DP * density
    private val haloExpandPx = HALO_EXPAND_DP * density
    private val originTickHalfWidth = ORIGIN_TICK_WIDTH_DP * density / 2f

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

    /** 正在播出的节目处于回看态时标出真实直播进度；普通直播或已播完节目传 null */
    fun setLiveProgress(value: Float?) {
        val clamped = value?.coerceIn(0f, 1f)
        if (liveProgress == clamped) return
        liveProgress = clamped
        invalidate()
    }

    /**
     * 非空：seek 中，圆球与鲜红条移到 [fraction] 并柔和放大（[animate] 为真时走短缓动，按键连按更丝滑）；
     * null：恢复实际进度（取消时可平滑弹回，首帧接管时直接落位）。
     */
    fun setSeekPreview(fraction: Float?, animate: Boolean = false) {
        if (fraction != null) {
            val entering = seekThumbFraction == null && !seekReturning
            val clamped = fraction.coerceIn(0f, 1f)
            val startFrom = if (entering) progress else displayedSeekFraction
            seekReturning = false
            seekThumbFraction = clamped
            animateSeekEmphasis(1f)
            if (animate && abs(clamped - startFrom) > EPSILON) {
                animateSeekPosition(
                    from = startFrom,
                    to = clamped,
                    durationMs = if (entering) SEEK_ENTER_MS else SEEK_STEP_MS,
                    returning = false,
                )
            } else {
                seekPosAnimator?.cancel()
                seekPosAnimator = null
                displayedSeekFraction = clamped
                invalidate()
            }
            return
        }
        val wasActive = seekThumbFraction != null || seekReturning
        val startFrom = displayedSeekFraction
        seekThumbFraction = null
        animateSeekEmphasis(0f)
        if (animate && wasActive && abs(progress - startFrom) > EPSILON) {
            seekReturning = true
            animateSeekPosition(
                from = startFrom,
                to = progress,
                durationMs = SEEK_RETURN_MS,
                returning = true,
            )
        } else {
            seekPosAnimator?.cancel()
            seekPosAnimator = null
            seekReturning = false
            invalidate()
        }
    }

    private fun animateSeekPosition(
        from: Float,
        to: Float,
        durationMs: Long,
        returning: Boolean,
    ) {
        seekPosAnimator?.cancel()
        displayedSeekFraction = from
        val anim = ValueAnimator.ofFloat(from, to).apply {
            duration = durationMs
            interpolator = Motion.FLUID_OUT
            addUpdateListener { a ->
                displayedSeekFraction = a.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (seekPosAnimator === animation) {
                        seekPosAnimator = null
                        if (returning) {
                            seekReturning = false
                            invalidate()
                        }
                    }
                }
            })
        }
        seekPosAnimator = anim
        anim.start()
    }

    /**
     * 提交 seek 后由新流接管：直接把圆球当前落位接管为真实进度基线并取消旧补间，
     * 仅柔和收缩圆球和光晕，彻底消除松手后「先弹回旧进度再滑回来」的弹跳。
     */
    fun finishSeekAtPreview() {
        if (seekThumbFraction == null && !seekReturning) return
        val landed = seekThumbFraction ?: displayedSeekFraction
        animator?.cancel()
        animator = null
        seekPosAnimator?.cancel()
        seekPosAnimator = null
        seekReturning = false
        progress = landed
        targetProgress = landed
        seekThumbFraction = null
        animateSeekEmphasis(0f)
        invalidate()
    }

    private fun animateSeekEmphasis(target: Float) {
        if (target == targetSeekEmphasis && emphasisAnimator?.isRunning == true) return
        targetSeekEmphasis = target
        emphasisAnimator?.cancel()
        if (seekEmphasis == target) return
        emphasisAnimator = ValueAnimator.ofFloat(seekEmphasis, target).apply {
            duration = Motion.INDICATOR_FADE_MS
            interpolator = Motion.FLUID_OUT
            addUpdateListener { anim ->
                seekEmphasis = anim.animatedValue as Float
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
        seekPosAnimator?.cancel()
        seekPosAnimator = null
        emphasisAnimator?.cancel()
        emphasisAnimator = null
        seekReturning = false
        val target = seekThumbFraction
        if (target != null) {
            displayedSeekFraction = target
            seekEmphasis = 1f
            targetSeekEmphasis = 1f
        } else {
            seekEmphasis = 0f
            targetSeekEmphasis = 0f
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val emphasis = seekEmphasis.coerceIn(0f, 1f)
        val cy = h / 2f
        val halfH = minOf(cy, baseBarHalfHeight * (1f + BAR_THICKEN_RATIO * emphasis))
        val barTop = cy - halfH
        val barBottom = cy + halfH
        val minFill = halfH * 2f

        rect.set(0f, barTop, w, barBottom)
        canvas.drawRoundRect(rect, halfH, halfH, trackPaint)

        val activePreview = seekThumbFraction != null || seekReturning
        val activeFill = if (activePreview) displayedSeekFraction else progress
        val reference = liveProgress ?: if (activePreview) progress else null

        // 半透明浅红保留真实直播进度（或往期回看定位时的原播放点）
        if (reference != null && reference > activeFill + ORIGIN_TICK_THRESHOLD) {
            val refWidth = (w * reference).coerceAtLeast(minFill).coerceAtMost(w)
            rect.set(0f, barTop, refWidth, barBottom)
            canvas.drawRoundRect(rect, halfH, halfH, ghostFillPaint)
        }
        if (activeFill > 0f) {
            val fillWidth = (w * activeFill).coerceAtLeast(minFill).coerceAtMost(w)
            rect.set(0f, barTop, fillWidth, barBottom)
            canvas.drawRoundRect(rect, halfH, halfH, fillPaint)
        }
        // 细白竖线常驻标出真实直播进度（定位往期节目时标出起跳前的播放位置）
        val showRefTick = reference != null && if (activePreview) {
            abs(activeFill - reference) > ORIGIN_TICK_THRESHOLD
        } else {
            reference > activeFill + ORIGIN_TICK_THRESHOLD
        }
        if (showRefTick) {
            val tickX = (w * reference).coerceIn(
                originTickHalfWidth,
                (w - originTickHalfWidth).coerceAtLeast(originTickHalfWidth),
            )
            val tickHalfH = halfH * ORIGIN_TICK_HEIGHT_RATIO
            rect.set(tickX - originTickHalfWidth, cy - tickHalfH, tickX + originTickHalfWidth, cy + tickHalfH)
            canvas.drawRoundRect(rect, originTickHalfWidth, originTickHalfWidth, originTickPaint)
        }

        // 仅支持回看的节目显示圆球（停靠预览态隐藏）；定位态放大带柔和光晕更易瞄准
        if (activePreview || (seekable && idleThumbVisible)) {
            val r = idleThumbRadius + (seekThumbRadius - idleThumbRadius) * emphasis
            val cx = (w * activeFill).coerceIn(r, (w - r).coerceAtLeast(r))
            if (emphasis > 0.02f) {
                haloPaint.alpha = (HALO_MAX_ALPHA * emphasis).roundToInt()
                canvas.drawCircle(cx, cy, r + haloExpandPx * emphasis, haloPaint)
            }
            canvas.drawCircle(cx, cy, r, thumbPaint)
            canvas.drawCircle(cx, cy, r - thumbRingPaint.strokeWidth / 2f, thumbRingPaint)
            canvas.drawCircle(cx, cy, r + thumbShadowPaint.strokeWidth / 2f, thumbShadowPaint)
        }
    }

    private companion object {
        const val TRACK_COLOR = 0x4DFFFFFF
        const val GHOST_FILL_COLOR = 0x59FF4D4F
        const val FILL_COLOR = 0xFFFF4D4F.toInt()
        const val ORIGIN_TICK_COLOR = 0xCCFFFFFF.toInt()
        const val BAR_HEIGHT_DP = 4f
        const val THUMB_RADIUS_DP = 5
        const val SEEK_THUMB_RADIUS_DP = 7.5f
        const val HALO_EXPAND_DP = 4f
        const val HALO_MAX_ALPHA = 0x38
        const val THUMB_RING_DP = 2
        const val THUMB_RING_COLOR = 0xFFFFFFFF.toInt()
        const val THUMB_SHADOW_COLOR = 0x4D000000
        const val BAR_THICKEN_RATIO = 0.45f
        const val ORIGIN_TICK_WIDTH_DP = 2f
        const val ORIGIN_TICK_HEIGHT_RATIO = 1.6f
        const val ORIGIN_TICK_THRESHOLD = 0.008f
        const val EPSILON = 0.0005f
        const val SEEK_ENTER_MS = 130L
        const val SEEK_STEP_MS = 95L
        const val SEEK_RETURN_MS = 150L
    }
}
