package com.zentv.app

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController

fun Context.dp(value: Int): Int =
    (value * resources.displayMetrics.density).toInt()

/**
 * 是不是电视（盒子、电视一体机）：主要靠遥控器操作。
 *
 * 不能只看有没有触屏：电视和不少盒子也声明了触屏，遥控器才是主要操作方式；
 * 没有触屏的设备也只能靠遥控器或按键操作。
 */
fun Context.isTv(): Boolean =
    !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) ||
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
        runsTelevisionInterface()

/** 系统是不是按电视界面在跑（桌面、设置都是电视那一套） */
private fun Context.runsTelevisionInterface(): Boolean =
    resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION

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

/** 全屏沉浸式，手机和电视盒子通用。 */
fun Activity.hideSystemBars() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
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
