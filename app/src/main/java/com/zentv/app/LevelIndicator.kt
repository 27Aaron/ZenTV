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
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PILL_COLOR }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpF(0.8f).coerceAtLeast(1f)
        color = STROKE_COLOR
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TRACK_COLOR }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FILL_COLOR }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dpF(1.6f).coerceAtLeast(1.8f)
    }
    private val mutedCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FILL_COLOR
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dpF(1.7f).coerceAtLeast(2f)
    }

    private val pill = RectF()
    private val barTrack = RectF()
    private val barFill = RectF()
    private val waveArc = RectF()
    private val speakerPath = Path()

    private var kind = Kind.BRIGHTNESS
    private var value = ""
    private var targetFraction = 0f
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

    override fun onDraw(canvas: Canvas) {
        val inset = strokePaint.strokeWidth
        pill.set(inset, inset, width - inset, height - inset)
        val radius = pill.height() / 2f
        canvas.drawRoundRect(pill, radius, radius, pillPaint)
        canvas.drawRoundRect(pill, radius, radius, strokePaint)

        val cy = height / 2f
        val sidePad = dpF(SIDE_PADDING_DP)
        val iconSize = dpF(ICON_SIZE_DP)
        val iconCx = sidePad + iconSize / 2f
        drawIcon(canvas, iconCx, cy, iconSize / 2f)

        val valueRight = width - sidePad
        val valueSlotW = dpF(VALUE_SLOT_WIDTH_DP)
        val barLeft = sidePad + iconSize + dpF(ICON_BAR_GAP_DP)
        val barRight = valueRight - valueSlotW - dpF(BAR_VALUE_GAP_DP)
        val barH = dpF(BAR_HEIGHT_DP).coerceAtLeast(2f)
        val barTop = cy - barH / 2f
        val barBottom = cy + barH / 2f
        val barRadius = barH / 2f

        barTrack.set(barLeft, barTop, barRight, barBottom)
        canvas.drawRoundRect(barTrack, barRadius, barRadius, trackPaint)
        if (displayFraction > 0.001f) {
            val fillWidth = ((barRight - barLeft) * displayFraction).coerceIn(barH, barRight - barLeft)
            barFill.set(barLeft, barTop, barLeft + fillWidth, barBottom)
            canvas.drawRoundRect(barFill, barRadius, barRadius, fillPaint)
        }

        valuePaint.color = if (kind == Kind.MUTED) MUTED_TEXT_COLOR else Color.WHITE
        val baseline = cy - valueBaselineOffset
        canvas.drawText(value, valueRight, baseline, valuePaint)
    }

    private fun drawIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        when (kind) {
            Kind.BRIGHTNESS -> {
                // 中心圆与 8 道光芒随亮度微微旋转并舒展，手感更灵动
                val coreR = r * (0.34f + 0.08f * displayFraction)
                canvas.drawCircle(cx, cy, coreR, iconFillPaint)
                val inner = r * 0.60f
                val outer = r * (0.76f + 0.22f * displayFraction)
                val spinRad = displayFraction * (PI / 3.0)
                iconStrokePaint.alpha = (185 + (70 * displayFraction).roundToInt()).coerceIn(0, 255)
                for (i in 0 until 8) {
                    val angle = i * (PI / 4.0) + spinRad
                    val dx = cos(angle).toFloat()
                    val dy = sin(angle).toFloat()
                    canvas.drawLine(cx + dx * inner, cy + dy * inner, cx + dx * outer, cy + dy * outer, iconStrokePaint)
                }
                iconStrokePaint.alpha = 255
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
                canvas.drawPath(speakerPath, iconFillPaint)

                if (kind == Kind.MUTED) {
                    val xLeft = cx + r * 0.30f
                    val xRight = cx + r * 0.84f
                    val xHalf = r * 0.27f
                    canvas.drawLine(xLeft, cy - xHalf, xRight, cy + xHalf, mutedCrossPaint)
                    canvas.drawLine(xRight, cy - xHalf, xLeft, cy + xHalf, mutedCrossPaint)
                } else {
                    val wave1 = r * 0.42f
                    iconStrokePaint.alpha = 255
                    waveArc.set(coneRight - wave1 * 0.48f, cy - wave1, coneRight + wave1 * 1.12f, cy + wave1)
                    canvas.drawArc(waveArc, -46f, 92f, false, iconStrokePaint)
                    if (displayFraction > 0.35f) {
                        val outerAlpha = (((displayFraction - 0.35f) / 0.35f).coerceIn(0f, 1f) * 255f).roundToInt()
                        iconStrokePaint.alpha = outerAlpha
                        val wave2 = r * 0.78f
                        waveArc.set(coneRight - wave2 * 0.44f, cy - wave2, coneRight + wave2 * 1.06f, cy + wave2)
                        canvas.drawArc(waveArc, -46f, 92f, false, iconStrokePaint)
                        iconStrokePaint.alpha = 255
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
        this.targetFraction = nextFraction

        fractionAnimator?.cancel()
        if (!wasVisible || kind == Kind.BRIGHTNESS) {
            displayFraction = nextFraction
        } else if (displayFraction != nextFraction) {
            fractionAnimator = ValueAnimator.ofFloat(displayFraction, nextFraction).apply {
                duration = Motion.HUD_BAR_SMOOTH_MS
                interpolator = Motion.FLUID_OUT
                addUpdateListener { anim ->
                    displayFraction = anim.animatedValue as Float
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
        const val FILL_COLOR = 0xFFFF4D4F.toInt()
        const val MUTED_TEXT_COLOR = 0xFFB0B0B0.toInt()
    }
}
