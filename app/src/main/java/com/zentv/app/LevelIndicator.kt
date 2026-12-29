package com.zentv.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 手机端亮度/音量的极简单行药丸指示器：
 * 左动态图标（太阳随亮度微转舒展、喇叭声波分级、静音红叉）— 中品牌红圆角进度槽 — 右等宽数值。
 *
 * 手指一动就出现，停手约 0.9 秒后淡出。整块是一个自绘 View，不建子视图，
 * 绘制期零分配，滑动的每一帧都稳。
 */
internal class LevelIndicator(context: Context) : View(context) {

    enum class Kind {
        BRIGHTNESS,
        VOLUME,
        MUTED,
    }

    private val handler = Handler(Looper.getMainLooper())
    private val density = resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).roundToInt()
    private fun dpF(value: Float): Float = value * density

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.RIGHT
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.5f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        fontFeatureSettings = "tnum"
    }
    /** 字号固定，提前算好基线偏移，避免 onDraw 每帧分配 FontMetrics */
    private val valueBaselineOffset = (valuePaint.fontMetrics.ascent + valuePaint.fontMetrics.descent) / 2f
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val pillStrokeW = dpF(0.8f).coerceAtLeast(1f)
    private val iconStrokeW = dpF(1.6f).coerceAtLeast(1.8f)
    private val mutedCrossW = dpF(1.7f).coerceAtLeast(2f)
    private val sidePad = dpF(SIDE_PADDING_DP)
    private val iconR = dpF(ICON_SIZE_DP) / 2f
    private val barH = dpF(BAR_HEIGHT_DP).coerceAtLeast(2f)
    private val barRadius = barH / 2f
    private val barLeft = sidePad + iconR * 2f + dpF(ICON_BAR_GAP_DP)
    private val valueSlotGap = dpF(VALUE_SLOT_WIDTH_DP) + dpF(BAR_VALUE_GAP_DP)

    private val pill = RectF()
    private val barTrack = RectF()
    private val barFill = RectF()
    private val waveArc = RectF()
    private val speakerPath = Path()
    private var pillRadius = 0f
    private var cy = 0f
    private var valueRight = 0f
    private var barWidth = 0f

    private var kind = Kind.BRIGHTNESS
    private var value = ""
    private var displayFraction = 0f
    private var fractionAnimator: ValueAnimator? = null
    private var showing = false

    private val hideRunnable = Runnable { fadeOut() }

    init {
        visibility = View.GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(WIDTH_DP), dp(HEIGHT_DP))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        pill.set(pillStrokeW, pillStrokeW, w - pillStrokeW, h - pillStrokeW)
        pillRadius = pill.height() / 2f
        cy = h / 2f
        valueRight = w - sidePad
        val barRight = valueRight - valueSlotGap
        barWidth = barRight - barLeft
        barTrack.set(barLeft, cy - barRadius, barRight, cy + barRadius)
    }

    override fun onDraw(canvas: Canvas) {
        fillPaint.color = PILL_COLOR
        canvas.drawRoundRect(pill, pillRadius, pillRadius, fillPaint)
        strokePaint.color = STROKE_COLOR
        strokePaint.strokeWidth = pillStrokeW
        canvas.drawRoundRect(pill, pillRadius, pillRadius, strokePaint)

        drawIcon(canvas, sidePad + iconR, cy, iconR)

        fillPaint.color = TRACK_COLOR
        canvas.drawRoundRect(barTrack, barRadius, barRadius, fillPaint)
        if (displayFraction > 0.001f && barWidth > 0f) {
            val fillWidth = (barWidth * displayFraction).coerceIn(barH, barWidth)
            barFill.set(barLeft, barTrack.top, barLeft + fillWidth, barTrack.bottom)
            fillPaint.color = BRAND_RED
            canvas.drawRoundRect(barFill, barRadius, barRadius, fillPaint)
        }

        valuePaint.color = if (kind == Kind.MUTED) MUTED_TEXT_COLOR else Color.WHITE
        canvas.drawText(value, valueRight, cy - valueBaselineOffset, valuePaint)
    }

    private fun drawIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        fillPaint.color = Color.WHITE
        when (kind) {
            Kind.BRIGHTNESS -> {
                // 中心圆与 8 道光芒随亮度微微旋转并舒展，手感更灵动
                val coreR = r * (0.34f + 0.08f * displayFraction)
                canvas.drawCircle(cx, cy, coreR, fillPaint)
                val inner = r * 0.60f
                val outer = r * (0.76f + 0.22f * displayFraction)
                val spinRad = displayFraction * (PI / 3.0)
                strokePaint.color = Color.WHITE
                strokePaint.strokeWidth = iconStrokeW
                strokePaint.alpha = (185 + (70 * displayFraction).roundToInt()).coerceIn(0, 255)
                for (i in 0 until 8) {
                    val angle = i * (PI / 4.0) + spinRad
                    val dx = cos(angle).toFloat()
                    val dy = sin(angle).toFloat()
                    canvas.drawLine(cx + dx * inner, cy + dy * inner, cx + dx * outer, cy + dy * outer, strokePaint)
                }
            }

            Kind.VOLUME, Kind.MUTED -> {
                speakerPath.reset()
                val bodyLeft = cx - r * 0.86f
                val bodyRight = cx - r * 0.44f
                val coneRight = cx + r * 0.04f
                speakerPath.moveTo(bodyLeft, cy - r * 0.28f)
                speakerPath.lineTo(bodyRight, cy - r * 0.28f)
                speakerPath.lineTo(coneRight, cy - r * 0.68f)
                speakerPath.lineTo(coneRight, cy + r * 0.68f)
                speakerPath.lineTo(bodyRight, cy + r * 0.28f)
                speakerPath.lineTo(bodyLeft, cy + r * 0.28f)
                speakerPath.close()
                canvas.drawPath(speakerPath, fillPaint)

                if (kind == Kind.MUTED) {
                    val xLeft = cx + r * 0.30f
                    val xRight = cx + r * 0.84f
                    val xHalf = r * 0.27f
                    strokePaint.color = BRAND_RED
                    strokePaint.strokeWidth = mutedCrossW
                    canvas.drawLine(xLeft, cy - xHalf, xRight, cy + xHalf, strokePaint)
                    canvas.drawLine(xRight, cy - xHalf, xLeft, cy + xHalf, strokePaint)
                } else {
                    val wave1 = r * 0.42f
                    strokePaint.color = Color.WHITE
                    strokePaint.strokeWidth = iconStrokeW
                    waveArc.set(coneRight - wave1 * 0.48f, cy - wave1, coneRight + wave1 * 1.12f, cy + wave1)
                    canvas.drawArc(waveArc, -46f, 92f, false, strokePaint)
                    if (displayFraction > 0.35f) {
                        strokePaint.alpha = (((displayFraction - 0.35f) / 0.35f).coerceIn(0f, 1f) * 255f).roundToInt()
                        val wave2 = r * 0.78f
                        waveArc.set(coneRight - wave2 * 0.44f, cy - wave2, coneRight + wave2 * 1.06f, cy + wave2)
                        canvas.drawArc(waveArc, -46f, 92f, false, strokePaint)
                    }
                }
            }
        }
    }

    /**
     * [fraction] 控制中间红色进度：
     * - 亮度是连续手指拖动，红条直接跟手零滞后（与右侧百分比严格同步）；
     * - 音量是离散格位，保留 140ms 平滑追随；
     * - 已经处于展示/入场途中时不反复取消重播 200ms 弹簧入场，消除拖动抖动。
     */
    fun show(kind: Kind, value: String, fraction: Float) {
        val wasVisible = visibility == View.VISIBLE && alpha > 0.05f
        val nextFraction = fraction.coerceIn(0f, 1f)
        this.kind = kind
        this.value = value

        fractionAnimator?.cancel()
        if (!wasVisible || kind == Kind.BRIGHTNESS) {
            displayFraction = nextFraction
        } else if (displayFraction != nextFraction) {
            val startFraction = displayFraction
            fractionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = Motion.HUD_BAR_SMOOTH_MS
                interpolator = Motion.FLUID_OUT
                addUpdateListener { anim ->
                    displayFraction = startFraction + (nextFraction - startFraction) * anim.animatedFraction
                    invalidate()
                }
                start()
            }
        }

        handler.removeCallbacks(hideRunnable)
        if (!showing || visibility != View.VISIBLE) {
            showing = true
            animate().cancel()
            if (visibility != View.VISIBLE) {
                alpha = 0f
                scaleX = ENTRY_SCALE
                scaleY = ENTRY_SCALE
                translationY = -dpF(ENTRY_SHIFT_DP)
                visibility = View.VISIBLE
            }
            animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(Motion.HUD_FADE_IN_MS)
                .setInterpolator(Motion.FLUID_SPRING)
                .start()
        }
        invalidate()
    }

    /** 手指还在动时每帧续一次，停手后从这里开始计时淡出 */
    fun scheduleHide() {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, HIDE_DELAY_MS)
    }

    /** 侧边栏展开等场景立即或快速收起，避免与停靠的顶部信息重叠 */
    fun hide(immediate: Boolean = false) {
        handler.removeCallbacks(hideRunnable)
        if (immediate) {
            showing = false
            fractionAnimator?.cancel()
            fractionAnimator = null
            animate().cancel()
            visibility = View.GONE
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
            translationY = 0f
            return
        }
        fadeOut()
    }

    fun destroy() {
        showing = false
        handler.removeCallbacksAndMessages(null)
        fractionAnimator?.cancel()
        fractionAnimator = null
        animate().cancel()
    }

    private fun fadeOut() {
        showing = false
        animate().cancel()
        if (visibility != View.VISIBLE) return
        animate()
            .alpha(0f)
            .scaleX(EXIT_SCALE)
            .scaleY(EXIT_SCALE)
            .translationY(-dpF(EXIT_SHIFT_DP))
            .setDuration(Motion.HUD_FADE_OUT_MS)
            .setInterpolator(Motion.FLUID_IN_OUT)
            .withEndAction {
                if (alpha == 0f) {
                    visibility = View.GONE
                    scaleX = 1f
                    scaleY = 1f
                    translationY = 0f
                }
            }
            .start()
    }

    private companion object {
        const val WIDTH_DP = 196
        const val HEIGHT_DP = 36
        const val SIDE_PADDING_DP = 14f
        const val ICON_SIZE_DP = 16f
        const val ICON_BAR_GAP_DP = 10f
        const val BAR_VALUE_GAP_DP = 8f
        const val VALUE_SLOT_WIDTH_DP = 28f
        const val BAR_HEIGHT_DP = 4f
        const val HIDE_DELAY_MS = 900L
        const val ENTRY_SCALE = 0.94f
        const val EXIT_SCALE = 0.96f
        const val ENTRY_SHIFT_DP = 10f
        const val EXIT_SHIFT_DP = 6f
        const val PILL_COLOR = 0xD40A0A0A.toInt()
        const val STROKE_COLOR = 0x29FFFFFF
        const val TRACK_COLOR = 0x2EFFFFFF
        const val MUTED_TEXT_COLOR = 0xFFB0B0B0.toInt()
    }
}
