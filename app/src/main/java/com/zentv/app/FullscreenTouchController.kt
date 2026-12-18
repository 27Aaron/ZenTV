package com.zentv.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 手机端全屏触屏手势控制器（电视无触屏，不会走入这条路径）：
 * - 左半屏上下滑调亮度、右半屏上下滑调音量，居中显示 [LevelIndicator]；
 * - 向右横滑跟手拉出左侧选台栏（左边缘 32dp 留给系统返回手势）；
 * - 右半屏向左横滑跟手拉出右侧节目单（右边缘 32dp 留给系统返回手势）；
 * - 单击显隐节目浮层/开侧栏，双击循环切换画面比例（适应 / 裁剪 / 拉伸）。
 */
internal class FullscreenTouchController(
    private val activity: Activity,
    private val handler: Handler,
    private val levelIndicator: LevelIndicator,
    private val singleTapRunnable: Runnable,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun hideTouchGuide()
        fun resumeIfPaused(): Boolean
        fun onSingleTap()
        fun onDoubleTap()
        fun onDrawerPullBegin(): Int
        fun onDrawerPullUpdate(openFraction: Float)
        fun onDrawerPullFinish(commit: Boolean)
        fun onGuidePullBegin(): Int
        fun onGuidePullUpdate(openFraction: Float)
        fun onGuidePullFinish(commit: Boolean)
    }

    private val audioManager: AudioManager by lazy {
        activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    /** 窗口亮度（0.05~1）；小于 0 表示这次还没调过，跟随系统 */
    private var windowBrightness = -1f
    private var pullTracker: VelocityTracker? = null
    private val systemBrightnessMax: Int by lazy { resolveSystemBrightnessMax() }
    private var lastBrightnessPercent = -1
    private var lastVolumeLevel = -1

    @SuppressLint("ClickableViewAccessibility")
    fun createOverlayView(): View {
        val viewConfig = ViewConfiguration.get(activity)
        val slop = viewConfig.scaledTouchSlop.toFloat()
        val doubleTapSlop = viewConfig.scaledDoubleTapSlop.toFloat()
        val verticalEdgeGuard = activity.dp(EDGE_GESTURE_GUARD_DP).toFloat()
        var downX = 0f
        var downY = 0f
        var dragStartX = 0f
        var dragStartY = 0f
        var lastTapAt = 0L
        var lastTapX = 0f
        var lastTapY = 0f
        var mode = TOUCH_IDLE
        var onLeftHalf = true
        var startBrightness = 1f
        var startVolume = 0
        var gestureMaxVolume = 1
        var resumedOnDown = false
        var activePanelWidth = 1
        var pullOpenFraction = 0f
        var pullCrossedThreshold = false

        fun finishDrawerPull(commit: Boolean) {
            callbacks.onDrawerPullFinish(commit)
            pullOpenFraction = 0f
            pullCrossedThreshold = false
            recyclePullTracker()
        }

        fun finishGuidePull(commit: Boolean) {
            callbacks.onGuidePullFinish(commit)
            pullOpenFraction = 0f
            pullCrossedThreshold = false
            recyclePullTracker()
        }

        return View(activity).apply {
            isFocusable = false
            isClickable = true
            setOnClickListener { callbacks.onSingleTap() }
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        callbacks.hideTouchGuide()
                        // 画面被别的应用暂停时，这一下只用来继续播放
                        resumedOnDown = callbacks.resumeIfPaused()
                        if (!resumedOnDown) {
                            downX = event.x
                            downY = event.y
                            dragStartX = event.x
                            dragStartY = event.y
                            mode = TOUCH_IDLE
                            pullOpenFraction = 0f
                            pullCrossedThreshold = false
                            onLeftHalf = event.x < v.width / 2f
                            recyclePullTracker()
                            pullTracker = VelocityTracker.obtain().apply { addMovement(event) }
                        }
                    }

                    MotionEvent.ACTION_POINTER_DOWN -> {
                        if (mode == TOUCH_LEVEL) levelIndicator.scheduleHide()
                        if (mode == TOUCH_DRAWER) finishDrawerPull(commit = false)
                        if (mode == TOUCH_GUIDE) finishGuidePull(commit = false)
                        mode = TOUCH_IGNORED
                        recyclePullTracker()
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (resumedOnDown) return@setOnTouchListener true
                        pullTracker?.addMovement(event)
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (mode == TOUCH_IDLE && (abs(dx) > slop || abs(dy) > slop)) {
                            handler.removeCallbacks(singleTapRunnable)
                            lastTapAt = 0L
                            val inVerticalDeadZone = downY < verticalEdgeGuard || downY > v.height - verticalEdgeGuard
                            mode = when {
                                abs(dy) > abs(dx) * VERTICAL_DOMINANCE -> {
                                    if (inVerticalDeadZone) {
                                        // 顶/底边缘留给系统通知栏和返回桌面手势，避免顺手把亮度或音量拉歪
                                        TOUCH_IGNORED
                                    } else {
                                        if (onLeftHalf) {
                                            startBrightness = currentBrightness()
                                            lastBrightnessPercent = (startBrightness * 100).roundToInt()
                                            showBrightness(startBrightness)
                                        } else {
                                            gestureMaxVolume = volumeMax()
                                            startVolume = currentVolume()
                                            lastVolumeLevel = startVolume
                                            showVolume(startVolume, gestureMaxVolume)
                                        }
                                        // 越过 slop 锁定手势时重锚起点，消除首帧突跳
                                        dragStartX = event.x
                                        dragStartY = event.y
                                        TOUCH_LEVEL
                                    }
                                }

                                // 贴着左边缘的一小条留给系统侧滑返回手势，避免误拉出选台栏
                                dx > 0f && abs(dx) > abs(dy) * VERTICAL_DOMINANCE &&
                                    downX >= verticalEdgeGuard -> {
                                    levelIndicator.hide()
                                    dragStartX = event.x
                                    dragStartY = event.y
                                    activePanelWidth = callbacks.onDrawerPullBegin().coerceAtLeast(1)
                                    TOUCH_DRAWER
                                }

                                // 右半屏往中间滑出节目单；贴着屏幕右边缘那一小条留给系统返回手势
                                dx < 0f && abs(dx) > abs(dy) * VERTICAL_DOMINANCE &&
                                    downX >= v.width / 2f && downX <= v.width - verticalEdgeGuard -> {
                                    levelIndicator.hide()
                                    dragStartX = event.x
                                    dragStartY = event.y
                                    activePanelWidth = callbacks.onGuidePullBegin().coerceAtLeast(1)
                                    TOUCH_GUIDE
                                }

                                else -> TOUCH_IGNORED
                            }
                        }
                        val activeDx = event.x - dragStartX
                        val activeDy = event.y - dragStartY
                        when (mode) {
                            TOUCH_LEVEL -> {
                                if (onLeftHalf) {
                                    val value = LevelGesture.brightness(startBrightness, activeDy, v.height)
                                    val percent = (value * 100).roundToInt()
                                    if (percent != lastBrightnessPercent) {
                                        val prev = lastBrightnessPercent
                                        lastBrightnessPercent = percent
                                        applyBrightness(value)
                                        showBrightness(value)
                                        if ((percent <= 5 && prev > 5) || (percent >= 100 && prev < 100)) {
                                            v.hapticTick()
                                        }
                                    }
                                } else {
                                    val maxVol = gestureMaxVolume
                                    val level = LevelGesture.volume(startVolume, activeDy, v.height, maxVol)
                                    if (level != lastVolumeLevel) {
                                        val prev = lastVolumeLevel
                                        lastVolumeLevel = level
                                        applyVolume(level)
                                        showVolume(level, maxVol)
                                        if ((level == 0 && prev > 0) || (level == maxVol && prev < maxVol)) {
                                            v.hapticTick()
                                        }
                                    }
                                }
                            }

                            TOUCH_DRAWER -> {
                                pullOpenFraction = (activeDx / activePanelWidth).coerceIn(0f, 1f)
                                val crossed = pullOpenFraction >= PULL_OPEN_FRACTION
                                if (crossed != pullCrossedThreshold) {
                                    pullCrossedThreshold = crossed
                                    if (crossed) v.hapticTick()
                                }
                                callbacks.onDrawerPullUpdate(pullOpenFraction)
                            }

                            TOUCH_GUIDE -> {
                                pullOpenFraction = (-activeDx / activePanelWidth).coerceIn(0f, 1f)
                                val crossed = pullOpenFraction >= PULL_OPEN_FRACTION
                                if (crossed != pullCrossedThreshold) {
                                    pullCrossedThreshold = crossed
                                    if (crossed) v.hapticTick()
                                }
                                callbacks.onGuidePullUpdate(pullOpenFraction)
                            }
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!resumedOnDown && mode == TOUCH_IDLE) {
                            val now = SystemClock.elapsedRealtime()
                            val isDoubleTap = now - lastTapAt <= DOUBLE_TAP_WINDOW_MS &&
                                abs(event.x - lastTapX) <= doubleTapSlop &&
                                abs(event.y - lastTapY) <= doubleTapSlop
                            if (isDoubleTap) {
                                handler.removeCallbacks(singleTapRunnable)
                                lastTapAt = 0L
                                v.hapticConfirm()
                                callbacks.onDoubleTap()
                            } else {
                                lastTapAt = now
                                lastTapX = event.x
                                lastTapY = event.y
                                handler.removeCallbacks(singleTapRunnable)
                                handler.postDelayed(singleTapRunnable, DOUBLE_TAP_WINDOW_MS)
                            }
                        }
                        if (mode == TOUCH_LEVEL) levelIndicator.scheduleHide()
                        when (mode) {
                            TOUCH_DRAWER -> {
                                pullTracker?.addMovement(event)
                                pullTracker?.computeCurrentVelocity(1000)
                                val vx = pullTracker?.xVelocity ?: 0f
                                val commit = pullOpenFraction >= PULL_OPEN_FRACTION || vx >= PULL_OPEN_VELOCITY
                                finishDrawerPull(commit)
                            }

                            TOUCH_GUIDE -> {
                                pullTracker?.addMovement(event)
                                pullTracker?.computeCurrentVelocity(1000)
                                val vx = pullTracker?.xVelocity ?: 0f
                                val commit = pullOpenFraction >= PULL_OPEN_FRACTION || vx <= -PULL_OPEN_VELOCITY
                                finishGuidePull(commit)
                            }

                            else -> recyclePullTracker()
                        }
                        resumedOnDown = false
                        mode = TOUCH_IDLE
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        if (mode == TOUCH_LEVEL) levelIndicator.scheduleHide()
                        if (mode == TOUCH_DRAWER) finishDrawerPull(commit = false)
                        if (mode == TOUCH_GUIDE) finishGuidePull(commit = false)
                        recyclePullTracker()
                        resumedOnDown = false
                        mode = TOUCH_IDLE
                    }
                }
                true
            }
        }
    }

    fun destroy() {
        recyclePullTracker()
    }

    private fun recyclePullTracker() {
        pullTracker?.recycle()
        pullTracker = null
    }

    private fun resolveSystemBrightnessMax(): Int {
        val id = activity.resources.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
        val value = if (id != 0) runCatching { activity.resources.getInteger(id) }.getOrDefault(0) else 0
        return if (value > 0) value else LevelGesture.DEFAULT_SYSTEM_MAX
    }

    private fun currentBrightness(): Float {
        if (windowBrightness < 0f) {
            val system = Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            windowBrightness = LevelGesture.brightnessFromSystem(system, systemBrightnessMax)
        }
        return windowBrightness
    }

    private fun applyBrightness(value: Float) {
        windowBrightness = value
        val attrs = activity.window.attributes
        if (attrs.screenBrightness != value) {
            attrs.screenBrightness = value
            activity.window.attributes = attrs
        }
    }

    private fun currentVolume(): Int = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

    private fun volumeMax(): Int =
        audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private fun applyVolume(level: Int) {
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
    }

    private fun showBrightness(value: Float) {
        levelIndicator.show(
            LevelIndicator.Kind.BRIGHTNESS,
            "${(value * 100).roundToInt()}%",
            value,
        )
    }

    private fun showVolume(level: Int, maxVol: Int) {
        levelIndicator.show(
            if (level == 0) LevelIndicator.Kind.MUTED else LevelIndicator.Kind.VOLUME,
            if (level == 0) "静音" else level.toString(),
            level.toFloat() / maxVol,
        )
    }

    private companion object {
        /** 主方向判定：纵向位移要是横向的 1.5 倍以上才算调亮度/音量 */
        const val VERTICAL_DOMINANCE = 1.5f
        const val TOUCH_IDLE = 0
        const val TOUCH_LEVEL = 1
        const val TOUCH_IGNORED = 2
        const val TOUCH_DRAWER = 3
        const val TOUCH_GUIDE = 4
        /** 全屏边缘安全带：避免横滑/竖滑误触发系统通知栏、返回桌面和侧滑返回 */
        const val EDGE_GESTURE_GUARD_DP = 32
        /** 双击切换画面比例的时间窗口 */
        const val DOUBLE_TAP_WINDOW_MS = 220L
        /** 全屏横滑拉出侧边栏/节目单：超过四分之一宽度或向右/左甩得够快就展开 */
        const val PULL_OPEN_FRACTION = 0.25f
        const val PULL_OPEN_VELOCITY = 700f
    }
}
