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
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 亮度/音量的居中指示：左边名字、右边数值，底边一条红色进度。
 *
 * 手指一动就出现，停手约 0.9 秒后淡出。整块是一个自绘 View，不建子视图：
 * 手机上每次滑动的每一帧都要更新数值，视图越少越稳。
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

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.RIGHT
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PILL_COLOR }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1).toFloat().coerceAtLeast(1f)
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
        strokeWidth = dp(1).toFloat().coerceAtLeast(1.4f)
    }

    private val pill = RectF()
    private val barTrack = RectF()
    private val barFill = RectF()
    private val waveArc = RectF()
    private val speakerPath = Path()

    private var kind = Kind.BRIGHTNESS
    private var label = ""
    private var value = ""
    private var targetFraction = 0f
    private var displayFraction = 0f
    private var fractionAnimator: ValueAnimator? = null

    private val hideRunnable = Runnable { fadeOut() }
    private val fadeInterpolator = DecelerateInterpolator(1.6f)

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

        val barLeft = dp(BAR_SIDE_PADDING_DP).toFloat()
        val barRight = width - barLeft
        val barTop = (height - dp(BAR_BOTTOM_PADDING_DP)).toFloat()
        val barBottom = barTop + dp(BAR_HEIGHT_DP).coerceAtLeast(1)
        val barRadius = dp(BAR_HEIGHT_DP).toFloat() / 2f
        barTrack.set(barLeft, barTop, barRight, barBottom)
        canvas.drawRoundRect(barTrack, barRadius, barRadius, trackPaint)
        if (displayFraction > 0f) {
            barFill.set(barLeft, barTop, barLeft + (barRight - barLeft) * displayFraction, barBottom)
            canvas.drawRoundRect(barFill, barRadius, barRadius, fillPaint)
        }

        // 图标与文字在进度条上方那一条里垂直居中
        val textCenter = (barTop - dp(TEXT_BAR_GAP_DP)) / 2f
        val iconSize = dp(ICON_SIZE_DP).toFloat()
        drawIcon(canvas, barLeft + iconSize / 2f, textCenter, iconSize / 2f)
        val labelX = barLeft + iconSize + dp(ICON_LABEL_GAP_DP)
        val baseline = textCenter - (labelPaint.fontMetrics.ascent + labelPaint.fontMetrics.descent) / 2f
        canvas.drawText(label, labelX, baseline, labelPaint)
        canvas.drawText(value, barRight, baseline, valuePaint)
    }

    private fun drawIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        when (kind) {
            Kind.BRIGHTNESS -> {
                canvas.drawCircle(cx, cy, r * 0.42f, iconFillPaint)
                val inner = r * 0.66f
                val outer = r * 0.96f
                for (i in 0 until 8) {
                    val angle = i * (PI / 4.0)
                    val dx = cos(angle).toFloat()
                    val dy = sin(angle).toFloat()
                    canvas.drawLine(cx + dx * inner, cy + dy * inner, cx + dx * outer, cy + dy * outer, iconStrokePaint)
                }
            }

            Kind.VOLUME, Kind.MUTED -> {
                speakerPath.reset()
                val bodyLeft = cx - r * 0.85f
                val bodyRight = cx - r * 0.42f
                val coneRight = cx + r * 0.05f
                speakerPath.moveTo(bodyLeft, cy - r * 0.30f)
                speakerPath.lineTo(bodyRight, cy - r * 0.30f)
                speakerPath.lineTo(coneRight, cy - r * 0.72f)
                speakerPath.lineTo(coneRight, cy + r * 0.72f)
                speakerPath.lineTo(bodyRight, cy + r * 0.30f)
                speakerPath.lineTo(bodyLeft, cy + r * 0.30f)
                speakerPath.close()
                canvas.drawPath(speakerPath, iconFillPaint)

                if (kind == Kind.MUTED) {
                    val xLeft = cx + r * 0.32f
                    val xRight = cx + r * 0.88f
                    val xHalf = r * 0.28f
                    canvas.drawLine(xLeft, cy - xHalf, xRight, cy + xHalf, iconStrokePaint)
                    canvas.drawLine(xRight, cy - xHalf, xLeft, cy + xHalf, iconStrokePaint)
                } else {
                    val wave1 = r * 0.46f
                    waveArc.set(coneRight - wave1 * 0.5f, cy - wave1, coneRight + wave1 * 1.1f, cy + wave1)
                    canvas.drawArc(waveArc, -45f, 90f, false, iconStrokePaint)
                    if (targetFraction > 0.5f) {
                        val wave2 = r * 0.80f
                        waveArc.set(coneRight - wave2 * 0.45f, cy - wave2, coneRight + wave2 * 1.05f, cy + wave2)
                        canvas.drawArc(waveArc, -45f, 90f, false, iconStrokePaint)
                    }
                }
            }
        }
    }

    /** [label] 是「亮度」/「音量」；[fraction] 控制底边红色进度，已可见时平滑追随目标值 */
    fun show(kind: Kind, label: String, value: String, fraction: Float) {
        val wasVisible = visibility == View.VISIBLE && alpha > 0.05f
        val nextFraction = fraction.coerceIn(0f, 1f)
        this.kind = kind
        this.label = label
        this.value = value
        this.targetFraction = nextFraction

        fractionAnimator?.cancel()
        if (!wasVisible) {
            displayFraction = nextFraction
        } else if (displayFraction != nextFraction) {
            fractionAnimator = ValueAnimator.ofFloat(displayFraction, nextFraction).apply {
                duration = BAR_SMOOTH_MS
                interpolator = fadeInterpolator
                addUpdateListener { anim ->
                    displayFraction = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        handler.removeCallbacks(hideRunnable)
        animate().cancel()
        if (visibility != View.VISIBLE) {
            alpha = 0f
            scaleX = ENTRY_SCALE
            scaleY = ENTRY_SCALE
            visibility = View.VISIBLE
        }
        animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(FADE_IN_MS)
            .setInterpolator(fadeInterpolator)
            .start()
        invalidate()
    }

    /** 手指还在动时每帧续一次，停手后从这里开始计时淡出 */
    fun scheduleHide() {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, HIDE_DELAY_MS)
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        fractionAnimator?.cancel()
        fractionAnimator = null
        animate().cancel()
    }

    private fun fadeOut() {
        animate().cancel()
        if (visibility != View.VISIBLE) return
        animate()
            .alpha(0f)
            .scaleX(EXIT_SCALE)
            .scaleY(EXIT_SCALE)
            .setDuration(FADE_OUT_MS)
            .setInterpolator(fadeInterpolator)
            .withEndAction {
                if (alpha == 0f) {
                    visibility = View.GONE
                    scaleX = 1f
                    scaleY = 1f
                }
            }
            .start()
    }

    private companion object {
        const val WIDTH_DP = 206
        const val HEIGHT_DP = 46
        const val BAR_SIDE_PADDING_DP = 18
        const val BAR_BOTTOM_PADDING_DP = 13
        const val BAR_HEIGHT_DP = 3
        const val TEXT_BAR_GAP_DP = 4
        const val ICON_SIZE_DP = 14
        const val ICON_LABEL_GAP_DP = 7
        const val BAR_SMOOTH_MS = 90L
        const val HIDE_DELAY_MS = 900L
        const val FADE_IN_MS = 110L
        const val FADE_OUT_MS = 180L
        const val ENTRY_SCALE = 0.94f
        const val EXIT_SCALE = 0.96f
        const val PILL_COLOR = 0xD9000000.toInt()
        const val STROKE_COLOR = 0xFF2A2A2A.toInt()
        const val TRACK_COLOR = 0x40FFFFFF
        const val FILL_COLOR = 0xFFFF4D4F.toInt()
    }
}
