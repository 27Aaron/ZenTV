package com.zentv.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.roundToInt

/**
 * 亮度/音量的居中指示：左边名字、右边数值，底边一条红色进度。
 *
 * 手指一动就出现，停手约 0.9 秒后淡出。整块是一个自绘 View，不建子视图：
 * 手机上每次滑动的每一帧都要更新数值，视图越少越稳。
 */
internal class LevelIndicator(context: Context) : View(context) {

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

    private val pill = RectF()
    private val barTrack = RectF()
    private val barFill = RectF()

    private var label = ""
    private var value = ""
    private var fraction = 0f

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
        if (fraction > 0f) {
            barFill.set(barLeft, barTop, barLeft + (barRight - barLeft) * fraction, barBottom)
            canvas.drawRoundRect(barFill, barRadius, barRadius, fillPaint)
        }

        // 文字在进度条上方那一条里垂直居中
        val textCenter = (barTop - dp(TEXT_BAR_GAP_DP)) / 2f
        val baseline = textCenter - (labelPaint.fontMetrics.ascent + labelPaint.fontMetrics.descent) / 2f
        canvas.drawText(label, barLeft, baseline, labelPaint)
        canvas.drawText(value, barRight, baseline, valuePaint)
    }

    /** [label] 是「亮度」/「音量」；[fraction] 只影响底边的进度长度 */
    fun show(label: String, value: String, fraction: Float) {
        this.label = label
        this.value = value
        this.fraction = fraction.coerceIn(0f, 1f)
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
        const val WIDTH_DP = 196
        const val HEIGHT_DP = 46
        const val BAR_SIDE_PADDING_DP = 18
        const val BAR_BOTTOM_PADDING_DP = 13
        const val BAR_HEIGHT_DP = 3
        const val TEXT_BAR_GAP_DP = 4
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
