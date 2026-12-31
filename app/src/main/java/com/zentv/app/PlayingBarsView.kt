package com.zentv.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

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

    fun setColor(color: Int) {
        if (paint.color == color) return
        paint.color = color
        invalidate()
    }

    fun setRunning(running: Boolean) {
        if (wantRunning == running) return
        wantRunning = running
        syncAnimator()
    }

    /** 一步同步可见性与波形动画启停：非激活项先停动画再隐藏，避免残留帧。 */
    fun setActive(active: Boolean, running: Boolean) {
        if (active) {
            visibility = View.VISIBLE
            setRunning(running)
        } else {
            setRunning(false)
            visibility = View.GONE
        }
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
                interpolator = Motion.LINEAR
                addUpdateListener { a ->
                    phase = a.animatedFraction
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
        val twoPi = 2.0 * PI * phase
        for (i in 0 until 3) {
            // 双谐波（基频 + 2 倍频）在 phase 0..1 严格无缝闭合，三柱错相并按中柱偏高包络律动
            val wave = 0.62f * sin(twoPi + PHASE_1[i]).toFloat() + 0.38f * sin(2.0 * twoPi + PHASE_2[i]).toFloat()
            val norm = (0.5f + 0.5f * wave).coerceIn(0f, 1f)
            val fraction = (0.22f + 0.78f * norm) * BAR_PEAKS[i]
            val barH = (h * fraction).coerceAtLeast(barW)
            // 三根柱子和它们之间的两个间隙一样宽
            val left = i * (barW + barW)
            barRect.set(left, h - barH, left + barW, h)
            canvas.drawRoundRect(barRect, radius, radius, paint)
        }
    }

    companion object {
        const val BARS_SIZE_DP = 13
        const val BARS_MARGIN_START_DP = Spacing.PLAYING_BARS_GAP
        private const val BARS_CYCLE_MS = 1100L
        private val BAR_PEAKS = floatArrayOf(0.80f, 1.0f, 0.85f)
        private val PHASE_1 = doubleArrayOf(0.0, 1.9, 3.8)
        private val PHASE_2 = doubleArrayOf(0.8, 3.1, 5.2)
    }
}
