package com.zentv.app

import kotlin.math.roundToInt

/**
 * 手机左右半屏上下滑的换算：左半屏调亮度，右半屏调音量。
 *
 * 每次都从「按下那一刻的值 + 这次手势的总位移」重新算，不用累加器：
 * 手指来回移动时数值跟着回退，不会越滑越偏。滑过一屏大约走完整个量程，
 * 留一点余量，免得从屏幕一头滑到另一头还调不满。
 */
internal object LevelGesture {

    /** 亮度最低留一点：调到全黑连指示条都看不见，老人找不回来 */
    const val MIN_BRIGHTNESS = 0.05f

    private const val BRIGHTNESS_TRAVEL = 0.9f
    private const val VOLUME_TRAVEL = 0.8f

    /** 手指往上（[dyPx] 为负）变大 */
    fun brightness(start: Float, dyPx: Float, heightPx: Int): Float {
        if (heightPx <= 0) return start.coerceIn(MIN_BRIGHTNESS, 1f)
        val delta = -dyPx / (heightPx * BRIGHTNESS_TRAVEL)
        return (start + delta).coerceIn(MIN_BRIGHTNESS, 1f)
    }

    /** 连续浮点音量比例（0..1），手指往上（[dyPx] 为负）变大，供音量 HUD 1:1 跟手显示 */
    fun volumeFraction(startFraction: Float, dyPx: Float, heightPx: Int): Float {
        if (heightPx <= 0) return startFraction.coerceIn(0f, 1f)
        val delta = -dyPx / (heightPx * VOLUME_TRAVEL)
        return (startFraction + delta).coerceIn(0f, 1f)
    }

    fun volume(start: Int, dyPx: Float, heightPx: Int, max: Int): Int {
        if (heightPx <= 0 || max <= 0) return start.coerceIn(0, max.coerceAtLeast(0))
        val delta = -dyPx / (heightPx * VOLUME_TRAVEL) * max
        return (start + delta).roundToInt().coerceIn(0, max)
    }

    /** 标准 Android 系统亮度上限（国产 OEM 常见 1023 / 2047 / 4095） */
    const val DEFAULT_SYSTEM_MAX = 255

    /**
     * 从系统亮度换算成窗口亮度，并夹到可视范围。
     * 小米/OPPO/vivo/三星等 ROM 的 `SCREEN_BRIGHTNESS` 上限常见为 1023/2047/4095；
     * 优先按调用方读到的系统上限换算，若读取失败且原始值超过 255，按常见 OEM 档位推断上限，
     * 避免手指一碰左半屏就瞬间拉满 100% 刺眼。
     */
    fun brightnessFromSystem(raw: Int, maxBrightness: Int = DEFAULT_SYSTEM_MAX): Float {
        val ceiling = when {
            maxBrightness > DEFAULT_SYSTEM_MAX -> maxOf(maxBrightness, raw)
            raw > DEFAULT_SYSTEM_MAX -> when {
                raw <= 1023 -> 1023
                raw <= 2047 -> 2047
                raw <= 4095 -> 4095
                else -> raw
            }
            else -> DEFAULT_SYSTEM_MAX
        }
        return (raw / ceiling.toFloat()).coerceIn(MIN_BRIGHTNESS, 1f)
    }
}
