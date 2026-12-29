package com.zentv.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

fun Context.dp(value: Int): Int =
    (value * resources.displayMetrics.density).toInt()

/** 硬件特性在进程生命周期内不变，缓存一次避免按键音效/浮层刷新热路径反复走 PackageManager Binder IPC */
@Volatile
private var cachedHardwareTv: Boolean? = null

/**
 * 是不是电视（盒子、电视一体机）：主要靠遥控器操作。
 *
 * 不能只看有没有触屏：电视和不少盒子也声明了触屏，遥控器才是主要操作方式；
 * 没有触屏的设备也只能靠遥控器或按键操作。
 */
fun Context.isTv(): Boolean {
    val hwTv = cachedHardwareTv ?: (
        !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        ).also { cachedHardwareTv = it }
    return hwTv || runsTelevisionInterface()
}

/** 系统是不是按电视界面在跑（桌面、设置都是电视那一套） */
private fun Context.runsTelevisionInterface(): Boolean =
    resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION

/** 电视端遥控器按键音效：遵循系统按键音设置，手机端不额外发声 */
fun View.playTvSound(soundConstant: Int = SoundEffectConstants.CLICK) {
    if (context.isTv()) {
        playSoundEffect(soundConstant)
    }
}

/** 手机端刻度微震动（滚轮过格、手势跨过阈值、亮度/音量触边）；电视无马达直接忽略 */
fun View.hapticTick() {
    if (!context.isTv()) {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }
}

/** 手机端轻确认震动（设置项生效）；遵循系统触感反馈开关 */
fun View.hapticConfirm() {
    if (context.isTv()) return
    val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        HapticFeedbackConstants.CONFIRM
    } else {
        HapticFeedbackConstants.KEYBOARD_TAP
    }
    performHapticFeedback(constant)
}

/** 手机端按压微缩放阻尼反馈；只观察触摸事件不消耗，不可点击行（如未来/不可回看节目）不响应 */
@SuppressLint("ClickableViewAccessibility")
fun View.attachTouchPressScale(pressedScale: Float = 0.97f) {
    if (context.isTv()) return
    var pressed = false
    setOnTouchListener { v, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!v.isClickable) return@setOnTouchListener false
                pressed = true
                v.animate().cancel()
                v.animate()
                    .scaleX(pressedScale)
                    .scaleY(pressedScale)
                    .setDuration(Motion.PRESS_DOWN_MS)
                    .setInterpolator(Motion.FLUID_OUT)
                    .start()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pressed || v.scaleX != 1f || v.scaleY != 1f) {
                    pressed = false
                    v.animate().cancel()
                    if (v.scaleX != 1f || v.scaleY != 1f) {
                        v.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(Motion.PRESS_UP_MS)
                            .setInterpolator(Motion.FLUID_SPRING)
                            .start()
                    }
                }
            }
        }
        false
    }
}

/** 全屏沉浸式，手机和电视盒子通用；API 28~34 放行短边挖孔区避免画面留黑边。 */
fun Activity.hideSystemBars() {
    if (Build.VERSION.SDK_INT in Build.VERSION_CODES.P..Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val attrs = window.attributes
        if (attrs.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = attrs
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }
        window.insetsController?.apply {
            hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    } else {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }
}
