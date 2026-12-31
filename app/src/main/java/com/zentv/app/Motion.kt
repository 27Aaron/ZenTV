package com.zentv.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Color
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.TextView
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 全应用统一动效规范（零三方依赖，基于 API 21+ 原生 PathInterpolator）：
 *
 * 1. 曲线统一：用平滑的指数衰减贝塞尔替代生硬的 DecelerateInterpolator，
 *    开合、滑行、浮现都来自同一套物理世界；
 * 2. 节拍统一：侧边栏、右侧预览画面、停靠浮层共享完全一致的展开/收起/回弹时长，
 *    避免三者错位或快慢不一。
 */
internal object Motion {

    /** 快出长柔刹车（Apple / M3 Emphasized Decelerate）：展开、位移、画面缩放、浮层进场 */
    val FLUID_OUT = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    /** 柔和对称缓动：淡出、遮罩退场、颜色着色 */
    val FLUID_IN_OUT = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    /** 极克制的微弹性（约 2%~3% 余韵）：底杠滑行、按压回正、灵动胶囊浮现、撞墙回弹 */
    val FLUID_SPRING = PathInterpolator(0.34f, 1.26f, 0.64f, 1f)

    /** 匀速插值：音浪波形、加载流光、矢量图标时间轴共用单例 */
    val LINEAR = LinearInterpolator()

    /** 侧边栏展开 + 画面收缩 + 浮层停靠 */
    const val DRAWER_OPEN_MS = 300L

    /** 侧边栏收起 + 画面放大 + 浮层归位（收起略利落） */
    const val DRAWER_CLOSE_MS = 260L

    /** 跟手拖动未过线松手弹回：面板、画面、浮层严格同步 */
    const val DRAWER_SNAP_BACK_MS = 240L

    /** 滚轮单步对格与遥控器长按连切 */
    const val WHEEL_STEP_MS = 210L
    const val WHEEL_RAPID_MS = 95L

    /** 红色短底杠弹性滑行与淡入淡出 */
    const val INDICATOR_SLIDE_MS = 240L
    const val INDICATOR_FADE_MS = 140L

    /** 切换频道分组 / 进入设置页的方向性微过渡 */
    const val GROUP_SWITCH_MS = 220L

    /** 节目信息浮层淡入与淡出 */
    const val OVERLAY_FADE_IN_MS = 240L
    const val OVERLAY_FADE_OUT_MS = 300L

    /** 首帧出画黑场揭幕 */
    const val COVER_FADE_MS = 240L

    /** 底部提示卡片与悬浮胶囊 */
    const val CARD_FADE_IN_MS = 180L
    const val CARD_FADE_OUT_MS = 200L

    /** 亮度/音量灵动药丸进出 */
    const val HUD_FADE_IN_MS = 200L
    const val HUD_FADE_OUT_MS = 220L

    /** 暂停暗幕淡入淡出 */
    const val SCRIM_FADE_MS = 240L

    /** 节目单进度条平滑过渡 */
    const val PROGRESS_SMOOTH_MS = 220L

    /** 缩略图异步新图淡入 */
    const val THUMB_FADE_IN_MS = 160L

    /** 触屏按压与微弹性回正 */
    const val PRESS_DOWN_MS = 80L
    const val PRESS_UP_MS = 180L

    /** 文字颜色平滑过渡 */
    private const val COLOR_TRANSITION_MS = 180L

    /** 加载呼吸脉冲（封面红杠、慢换台胶囊） */
    const val PULSE_MS = 1200L

    /** 列表/焦点撞墙轻阻尼回弹 */
    const val BOUNDARY_OUT_MS = 65L
    const val BOUNDARY_BACK_MS = 150L

    /** 悬浮胶囊/卡片默认入场缩放起点 */
    const val FLOAT_ENTRY_SCALE = 0.94f

    private val COLOR_ANIM_TAG_KEY = R.color.ic_launcher_background

    /** 按剩余位移比例缩放收尾时长：拖过 80% 再松手不再生硬跑满整段时长 */
    fun scaledDuration(baseMs: Long, remainingFraction: Float, minMs: Long = 100L): Long {
        val clamped = remainingFraction.coerceIn(0f, 1f)
        return (baseMs * clamped).roundToLong().coerceIn(minMs.coerceAtMost(baseMs), baseMs)
    }

    /** 启动 `0f..1f` 比例进度补间，可选结束回调（收到动画实例便于校验是否已被替换）。 */
    fun startFractionAnimator(
        durationMs: Long,
        interpolator: TimeInterpolator = FLUID_OUT,
        onFraction: (Float) -> Unit,
        onEnd: ((Animator) -> Unit)? = null,
    ): ValueAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = durationMs
        this.interpolator = interpolator
        addUpdateListener { anim -> onFraction(anim.animatedFraction) }
        if (onEnd != null) {
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = onEnd(animation)
            })
        }
        start()
    }

    /** 创建无限往返透明度呼吸动画（统一使用 [FLUID_IN_OUT] 曲线与 [PULSE_MS] 节拍）。 */
    fun createAlphaPulse(
        target: View,
        minAlpha: Float,
        durationMs: Long = PULSE_MS,
    ): ObjectAnimator = ObjectAnimator.ofFloat(target, View.ALPHA, 1f, minAlpha).apply {
        duration = durationMs
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = FLUID_IN_OUT
    }

    /** 平滑过渡文字颜色，原始整型通道插值零装箱，视图卸载或结束后自动释放引用 */
    fun animateTextColor(view: TextView, targetColor: Int, animate: Boolean) {
        val prev = view.getTag(COLOR_ANIM_TAG_KEY) as? ValueAnimator
        prev?.cancel()
        val currentColor = view.currentTextColor
        if (!animate || !view.isAttachedToWindow || currentColor == targetColor) {
            view.setTag(COLOR_ANIM_TAG_KEY, null)
            view.setTextColor(targetColor)
            return
        }
        val a0 = Color.alpha(currentColor)
        val r0 = Color.red(currentColor)
        val g0 = Color.green(currentColor)
        val b0 = Color.blue(currentColor)
        val da = Color.alpha(targetColor) - a0
        val dr = Color.red(targetColor) - r0
        val dg = Color.green(targetColor) - g0
        val db = Color.blue(targetColor) - b0
        val anim = startFractionAnimator(
            durationMs = COLOR_TRANSITION_MS,
            interpolator = FLUID_IN_OUT,
            onFraction = { f ->
                if (!view.isAttachedToWindow) {
                    (view.getTag(COLOR_ANIM_TAG_KEY) as? ValueAnimator)?.cancel()
                    return@startFractionAnimator
                }
                view.setTextColor(
                    Color.argb(
                        (a0 + da * f).roundToInt(),
                        (r0 + dr * f).roundToInt(),
                        (g0 + dg * f).roundToInt(),
                        (b0 + db * f).roundToInt(),
                    ),
                )
            },
            onEnd = { animation ->
                if (view.getTag(COLOR_ANIM_TAG_KEY) === animation) {
                    view.setTag(COLOR_ANIM_TAG_KEY, null)
                }
            },
        )
        view.setTag(COLOR_ANIM_TAG_KEY, anim)
    }
}

/** 悬浮药丸/提示卡片微弹性浮现：隐藏态从 [shiftY]/[fromScale] 起步，已在场时平滑接续。 */
internal fun View.animateFloatReveal(
    shiftY: Float = 0f,
    fromScale: Float = Motion.FLOAT_ENTRY_SCALE,
    durationMs: Long = Motion.CARD_FADE_IN_MS,
) {
    animate().cancel()
    if (visibility != View.VISIBLE) {
        alpha = 0f
        scaleX = fromScale
        scaleY = fromScale
        if (shiftY != 0f) translationY = shiftY
        visibility = View.VISIBLE
    }
    animate()
        .alpha(1f)
        .scaleX(1f)
        .scaleY(1f)
        .translationY(0f)
        .setDuration(durationMs)
        .setInterpolator(Motion.FLUID_SPRING)
        .start()
}

/** 悬浮药丸/提示卡片柔和退场：淡出并微缩回位后执行 [onEnd]。 */
internal fun View.animateFloatDismiss(
    shiftY: Float = 0f,
    toScale: Float = Motion.FLOAT_ENTRY_SCALE,
    durationMs: Long = Motion.CARD_FADE_OUT_MS,
    onEnd: () -> Unit,
) {
    animate().cancel()
    val anim = animate()
        .alpha(0f)
        .scaleX(toScale)
        .scaleY(toScale)
        .setDuration(durationMs)
        .setInterpolator(Motion.FLUID_IN_OUT)
        .withEndAction(onEnd)
    if (shiftY != 0f) anim.translationY(shiftY)
    anim.start()
}

/** 到达列表/焦点边界时的轻阻尼撞墙回弹，再弹性归位到 ([restX], [restY])。 */
internal fun View.nudgeBoundary(
    dxPx: Float = 0f,
    dyPx: Float = 0f,
    restX: Float = 0f,
    restY: Float = 0f,
) {
    animate().setUpdateListener(null).cancel()
    animate()
        .translationX(restX + dxPx)
        .translationY(restY + dyPx)
        .setDuration(Motion.BOUNDARY_OUT_MS)
        .setInterpolator(Motion.FLUID_OUT)
        .withEndAction {
            animate()
                .translationX(restX)
                .translationY(restY)
                .setDuration(Motion.BOUNDARY_BACK_MS)
                .setInterpolator(Motion.FLUID_SPRING)
                .start()
        }
        .start()
}

/** 切换分组或翻天时的方向性水平滑入 + 淡入过渡。 */
internal fun View.animateSlideInX(
    fromShiftPx: Float,
    fromAlpha: Float = 0f,
    durationMs: Long = Motion.GROUP_SWITCH_MS,
    withLayer: Boolean = false,
) {
    animate().cancel()
    translationX = fromShiftPx
    alpha = fromAlpha
    val anim = animate()
        .translationX(0f)
        .alpha(1f)
        .setDuration(durationMs)
        .setInterpolator(Motion.FLUID_OUT)
    if (withLayer) anim.withLayer()
    anim.start()
}
