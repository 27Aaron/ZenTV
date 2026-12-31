package com.zentv.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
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

    /** 拖拽/步进跨入直播 60 秒吸附区时的圆球弹性微脉冲倍率 */
    private var snapPulseScale: Float = 1f
    private var snapPulseAnimator: ValueAnimator? = null

    /** 慢换台/切画质期间的进度条柔光流光（零每帧分配，仅在可见且加载态运行） */
    private var loadingShimmer: Boolean = false
    private var shimmerPhase: Float = 0f
    private var shimmerAnimator: ValueAnimator? = null
    private var shimmerWidthPx: Float = -1f
    private var shimmerShader: LinearGradient? = null
    private val shimmerMatrix = Matrix()
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var idleThumbVisible: Boolean = true
    private var seekable: Boolean = false
    /** 静息回看圆球显现度（0 = 隐藏，1 = 完整显现）：回看能力就绪或停靠切换时柔和浮现/隐去，避免生硬突闪 */
    private var idleThumbPresence: Float = 0f
    private var targetIdleThumbPresence: Float = 0f
    private var idleThumbAnimator: ValueAnimator? = null
    private var trackColor: Int = TRACK_COLOR
    private var fillColor: Int = OklchTheme.palette.onDarkMediaBrand
    private var ghostFillColor: Int = OklchTheme.palette.brandGhostFullscreen
    private val rect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val density = resources.displayMetrics.density
    private val baseBarHalfHeight = Spacing.PROGRESS_BAR_HEIGHT * density / 2f
    private val idleThumbRadius = context.dp(THUMB_RADIUS_DP).toFloat()
    private val seekThumbRadius = SEEK_THUMB_RADIUS_DP * density
    private val haloExpandPx = Spacing.PROGRESS_HALO_EXPAND * density
    private val originTickHalfWidth = ORIGIN_TICK_WIDTH_DP * density / 2f
    private val thumbRingStroke = context.dp(THUMB_RING_DP).toFloat()
    private val thumbShadowStroke = context.dp(1).toFloat()

    fun setTrackColor(color: Int) {
        if (trackColor == color) return
        trackColor = color
        invalidate()
    }

    fun setAccentColors(fill: Int, ghost: Int) {
        if (fillColor == fill && ghostFillColor == ghost) return
        fillColor = fill
        ghostFillColor = ghost
        invalidate()
    }

    fun setIdleThumbVisible(visible: Boolean) {
        if (idleThumbVisible == visible) return
        idleThumbVisible = visible
        syncIdleThumbPresence()
    }

    /** 当前节目能否回看：不可回看的节目不画圆球，回看节目单异步到达时柔和浮现 */
    fun setSeekable(value: Boolean) {
        if (seekable == value) return
        seekable = value
        syncIdleThumbPresence()
    }

    private fun syncIdleThumbPresence() {
        val target = if (seekable && idleThumbVisible) 1f else 0f
        if (target == targetIdleThumbPresence && (idleThumbAnimator?.isRunning == true || idleThumbPresence == target)) {
            return
        }
        targetIdleThumbPresence = target
        idleThumbAnimator?.cancel()
        idleThumbAnimator = null
        if (!isShown || idleThumbPresence == target) {
            idleThumbPresence = target
            invalidate()
            return
        }
        val start = idleThumbPresence
        idleThumbAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = IDLE_THUMB_FADE_MS
            interpolator = Motion.FLUID_OUT
            addUpdateListener { anim ->
                idleThumbPresence = start + (target - start) * anim.animatedFraction
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (idleThumbAnimator === animation) {
                        idleThumbAnimator = null
                        idleThumbPresence = target
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    /** 正在播出的节目处于回看态时标出真实直播进度；普通直播或已播完节目传 null */
    fun setLiveProgress(value: Float?) {
        val clamped = value?.coerceIn(0f, 1f)
        if (liveProgress == clamped) return
        liveProgress = clamped
        invalidate()
    }

    /** 跨入直播边缘吸附区时给圆球一次轻快的弹性脉冲反馈 */
    fun pulseLiveSnap() {
        snapPulseAnimator?.cancel()
        snapPulseAnimator = ValueAnimator.ofFloat(1f, LIVE_SNAP_PEAK_SCALE, 1f).apply {
            duration = LIVE_SNAP_PULSE_MS
            interpolator = Motion.FLUID_SPRING
            addUpdateListener { a ->
                snapPulseScale = a.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (snapPulseAnimator === animation) {
                        snapPulseAnimator = null
                        snapPulseScale = 1f
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    /** 慢换台/切画质期间在轨道上扫过轻柔流光，无阻塞地传递连接中状态 */
    fun setLoadingShimmer(active: Boolean) {
        if (loadingShimmer == active) return
        loadingShimmer = active
        syncShimmerAnimator()
        invalidate()
    }

    private fun syncShimmerAnimator() {
        val shouldRun = loadingShimmer && isShown
        if (!shouldRun) {
            shimmerAnimator?.cancel()
            shimmerAnimator = null
            shimmerPhase = 0f
            return
        }
        if (shimmerAnimator?.isRunning == true) return
        shimmerPhase = 0f
        shimmerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SHIMMER_CYCLE_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                shimmerPhase = a.animatedFraction
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncShimmerAnimator()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncShimmerAnimator()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelAnimation()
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
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = Motion.FLUID_OUT
            addUpdateListener { a ->
                displayedSeekFraction = from + (to - from) * a.animatedFraction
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
        val start = seekEmphasis
        emphasisAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = Motion.INDICATOR_FADE_MS
            interpolator = Motion.FLUID_OUT
            addUpdateListener { anim ->
                seekEmphasis = start + (target - start) * anim.animatedFraction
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
        val start = progress
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = Motion.PROGRESS_SMOOTH_MS
            interpolator = Motion.FLUID_OUT
            addUpdateListener { anim ->
                progress = start + (clamped - start) * anim.animatedFraction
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
        idleThumbAnimator?.cancel()
        idleThumbAnimator = null
        targetIdleThumbPresence = if (seekable && idleThumbVisible) 1f else 0f
        idleThumbPresence = targetIdleThumbPresence
        snapPulseAnimator?.cancel()
        snapPulseAnimator = null
        snapPulseScale = 1f
        shimmerAnimator?.cancel()
        shimmerAnimator = null
        shimmerPhase = 0f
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
        fillPaint.color = trackColor
        canvas.drawRoundRect(rect, halfH, halfH, fillPaint)

        val activePreview = seekThumbFraction != null || seekReturning
        val activeFill = if (activePreview) displayedSeekFraction else progress
        val reference = liveProgress ?: if (activePreview) progress else null
        val curR = (idleThumbRadius + (seekThumbRadius - idleThumbRadius) * emphasis) *
            snapPulseScale.coerceAtLeast(MIN_SNAP_SCALE)
        val minGapPx = curR + originTickHalfWidth + Spacing.PROGRESS_ORIGIN_TICK_GAP * density

        // 半透明浅红保留真实直播进度（或往期回看定位时的原播放点），超出圆球半径才绘制避免露头毛刺
        if (reference != null && w * (reference - activeFill) > curR) {
            val refWidth = (w * reference).coerceAtLeast(minFill).coerceAtMost(w)
            rect.set(0f, barTop, refWidth, barBottom)
            fillPaint.color = ghostFillColor
            canvas.drawRoundRect(rect, halfH, halfH, fillPaint)
        }
        if (activeFill > 0f) {
            val fillWidth = (w * activeFill).coerceAtLeast(minFill).coerceAtMost(w)
            rect.set(0f, barTop, fillWidth, barBottom)
            fillPaint.color = fillColor
            canvas.drawRoundRect(rect, halfH, halfH, fillPaint)
        }
        if (loadingShimmer && shimmerAnimator?.isRunning == true) {
            val bandW = w * SHIMMER_WIDTH_RATIO
            if (shimmerWidthPx != w || shimmerShader == null) {
                shimmerWidthPx = w
                shimmerShader = LinearGradient(
                    0f,
                    0f,
                    bandW,
                    0f,
                    SHIMMER_COLORS,
                    SHIMMER_STOPS,
                    Shader.TileMode.CLAMP,
                ).also { shimmerPaint.shader = it }
            }
            val startX = -bandW + (w + bandW * 2f) * shimmerPhase
            shimmerMatrix.setTranslate(startX, 0f)
            shimmerShader?.setLocalMatrix(shimmerMatrix)
            rect.set(0f, barTop, w, barBottom)
            canvas.drawRoundRect(rect, halfH, halfH, shimmerPaint)
        }
        // 细白竖线按真实像素净距避让圆球与光晕，消除近距离回退时竖线穿模进圆球
        val showRefTick = reference != null && if (activePreview) {
            w * abs(reference - activeFill) > minGapPx
        } else {
            w * (reference - activeFill) > minGapPx
        }
        if (showRefTick) {
            val tickX = (w * reference).coerceIn(
                originTickHalfWidth,
                (w - originTickHalfWidth).coerceAtLeast(originTickHalfWidth),
            )
            val tickHalfH = halfH * ORIGIN_TICK_HEIGHT_RATIO
            rect.set(tickX - originTickHalfWidth, cy - tickHalfH, tickX + originTickHalfWidth, cy + tickHalfH)
            fillPaint.color = ORIGIN_TICK_COLOR
            canvas.drawRoundRect(rect, originTickHalfWidth, originTickHalfWidth, fillPaint)
        }

        // 仅支持回看的节目显示圆球（停靠预览态隐藏）；回看就绪时柔和绽放，定位态放大带柔和光晕更易瞄准
        val thumbPresence = if (activePreview) 1f else idleThumbPresence.coerceIn(0f, 1f)
        if (thumbPresence > 0.01f) {
            val drawR = curR * (IDLE_THUMB_MIN_SCALE + (1f - IDLE_THUMB_MIN_SCALE) * thumbPresence)
            val cx = (w * activeFill).coerceIn(drawR, (w - drawR).coerceAtLeast(drawR))
            val snapBoost = ((snapPulseScale - 1f) / (LIVE_SNAP_PEAK_SCALE - 1f)).coerceIn(0f, 1f)
            val haloStrength = maxOf(emphasis, snapBoost)
            if (haloStrength > 0.02f) {
                fillPaint.color = fillColor
                fillPaint.alpha = (HALO_MAX_ALPHA * haloStrength * thumbPresence).roundToInt()
                canvas.drawCircle(cx, cy, drawR + haloExpandPx * haloStrength, fillPaint)
            }
            fillPaint.color = fillColor
            fillPaint.alpha = (255f * thumbPresence).roundToInt()
            canvas.drawCircle(cx, cy, drawR, fillPaint)
            strokePaint.color = THUMB_RING_COLOR
            strokePaint.alpha = (255f * thumbPresence).roundToInt()
            strokePaint.strokeWidth = thumbRingStroke
            canvas.drawCircle(cx, cy, (drawR - thumbRingStroke / 2f).coerceAtLeast(0f), strokePaint)
            strokePaint.color = THUMB_SHADOW_COLOR
            strokePaint.alpha = (Color.alpha(THUMB_SHADOW_COLOR) * thumbPresence).roundToInt()
            strokePaint.strokeWidth = thumbShadowStroke
            canvas.drawCircle(cx, cy, drawR + thumbShadowStroke / 2f, strokePaint)
        }
    }

    private companion object {
        const val TRACK_COLOR = 0x4DFFFFFF
        const val ORIGIN_TICK_COLOR = 0xCCFFFFFF.toInt()
        const val THUMB_RADIUS_DP = 5
        const val SEEK_THUMB_RADIUS_DP = 7.5f
        const val HALO_MAX_ALPHA = 0x38
        const val THUMB_RING_DP = 2
        const val THUMB_RING_COLOR = 0xFFFFFFFF.toInt()
        const val THUMB_SHADOW_COLOR = 0x4D000000
        const val BAR_THICKEN_RATIO = 0.45f
        const val ORIGIN_TICK_WIDTH_DP = 2f
        const val ORIGIN_TICK_HEIGHT_RATIO = 1.6f
        const val EPSILON = 0.0005f
        const val SEEK_ENTER_MS = 130L
        const val SEEK_STEP_MS = 95L
        const val SEEK_RETURN_MS = 150L
        const val IDLE_THUMB_FADE_MS = 160L
        const val IDLE_THUMB_MIN_SCALE = 0.6f
        const val LIVE_SNAP_PULSE_MS = 160L
        const val LIVE_SNAP_PEAK_SCALE = 1.18f
        const val MIN_SNAP_SCALE = 0.85f
        const val SHIMMER_CYCLE_MS = 1200L
        const val SHIMMER_WIDTH_RATIO = 0.30f
        val SHIMMER_COLORS = intArrayOf(0x00FFFFFF, 0x52FFFFFF, 0x00FFFFFF)
        val SHIMMER_STOPS = floatArrayOf(0f, 0.5f, 1f)
    }
}
