package com.zentv.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

/** 音浪符号的尺寸，选台滚轮和设置页共用 */
internal const val BARS_WIDTH_DP = 13
internal const val BARS_HEIGHT_DP = 13
internal const val BARS_MARGIN_START_DP = 8

private const val BARS_CYCLE_MS = 900L
private val BAR_PHASE_OFFSETS = doubleArrayOf(0.0, 2.1, 4.2)
private val BARS_INTERPOLATOR = LinearInterpolator()

/**
 * 正在播放频道/选项旁的三柱动态音浪符号（零三方依赖、onDraw 零分配）：
 * 懒创建动画，随视图实际可见性（含祖先与窗口可见性）自动启停，关闭或回收即停，不占后台电量和 CPU。
 */
internal class PlayingBarsView(context: Context, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private var phase: Float = 0.2f
    private var wantRunning: Boolean = false
    private var animator: ValueAnimator? = null

    fun setRunning(running: Boolean) {
        if (wantRunning == running) return
        wantRunning = running
        syncAnimator()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimator()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncAnimator()
    }

    private fun syncAnimator() {
        val active = wantRunning && isAttachedToWindow && isShown
        if (active) {
            val anim = animator ?: ValueAnimator.ofFloat(0f, 1f).apply {
                duration = BARS_CYCLE_MS
                repeatCount = ValueAnimator.INFINITE
                interpolator = BARS_INTERPOLATOR
                addUpdateListener { a ->
                    phase = a.animatedValue as Float
                    invalidate()
                }
            }.also { animator = it }
            if (!anim.isRunning) anim.start()
        } else {
            animator?.cancel()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val barW = w / 5f
        val radius = barW / 2f
        for (i in 0 until 3) {
            val angle = 2.0 * PI * phase + BAR_PHASE_OFFSETS[i]
            val fraction = 0.25f + 0.75f * (0.5f + 0.5f * sin(angle).toFloat())
            val barH = (h * fraction).coerceAtLeast(barW)
            // 三根柱子和它们之间的两个间隙一样宽
            val left = i * (barW + barW)
            barRect.set(left, h - barH, left + barW, h)
            canvas.drawRoundRect(barRect, radius, radius, paint)
        }
    }
}
