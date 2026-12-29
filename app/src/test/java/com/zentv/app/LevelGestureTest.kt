package com.zentv.app

import org.junit.Assert.assertEquals
import org.junit.Test

/** 手机左右半屏上下滑换算的单元测试。 */
class LevelGestureTest {

    @Test
    fun brightnessFollowsTheFingerAndStopsAtBothEnds() {
        // 往上滑变大、往下滑变小
        assertEquals(0.7f, LevelGesture.brightness(0.5f, -0.18f * 1000, 1000), 0.001f)
        assertEquals(0.3f, LevelGesture.brightness(0.5f, 0.18f * 1000, 1000), 0.001f)
        // 从屏幕一头滑到另一头能走完整个量程，但不会越界
        assertEquals(1f, LevelGesture.brightness(0.2f, -0.9f * 1000, 1000), 0.001f)
        assertEquals(LevelGesture.MIN_BRIGHTNESS, LevelGesture.brightness(0.2f, 0.9f * 1000, 1000), 0.001f)
        // 最低不会到全黑
        assertEquals(LevelGesture.MIN_BRIGHTNESS, LevelGesture.brightness(0f, 10f, 1000), 0.001f)
        // 还没布局完的 0 高度不除零
        assertEquals(0.5f, LevelGesture.brightness(0.5f, -100f, 0), 0.001f)
    }

    @Test
    fun volumeStepsAreRoundedAndClamped() {
        // 上下滑动方向和一屏的行程：从静音往上滑一屏到最大
        assertEquals(15, LevelGesture.volume(0, -0.8f * 1000, 1000, 15))
        assertEquals(0, LevelGesture.volume(15, 0.8f * 1000, 1000, 15))
        // 半程约一半，按整数级取整
        assertEquals(8, LevelGesture.volume(0, -0.4f * 1000, 1000, 15))
        // 越界夹住
        assertEquals(15, LevelGesture.volume(15, -500f, 1000, 15))
        assertEquals(0, LevelGesture.volume(0, 500f, 1000, 15))
        // 异常参数原样返回
        assertEquals(3, LevelGesture.volume(3, -100f, 0, 15))
        assertEquals(0, LevelGesture.volume(0, -100f, 1000, 0))
    }

    @Test
    fun volumeFractionFollowsContinuousFingerTravelAndClamps() {
        // 连续浮点比例：上滑半程走过 0.5，下滑对称回退
        assertEquals(0.5f, LevelGesture.volumeFraction(0f, -0.4f * 1000, 1000), 0.001f)
        assertEquals(0.25f, LevelGesture.volumeFraction(0.5f, 0.2f * 1000, 1000), 0.001f)
        // 两端夹在 0..1
        assertEquals(1f, LevelGesture.volumeFraction(0.8f, -500f, 1000), 0.001f)
        assertEquals(0f, LevelGesture.volumeFraction(0.2f, 500f, 1000), 0.001f)
        // 0 高度不除零并保持合法范围
        assertEquals(0.4f, LevelGesture.volumeFraction(0.4f, -100f, 0), 0.001f)
        assertEquals(1f, LevelGesture.volumeFraction(1.5f, 0f, 0), 0.001f)
    }

    @Test
    fun systemBrightnessIsMappedIntoTheVisibleRange() {
        assertEquals(LevelGesture.MIN_BRIGHTNESS, LevelGesture.brightnessFromSystem(0), 0.001f)
        assertEquals(0.5f, LevelGesture.brightnessFromSystem(128), 0.002f)
        assertEquals(1f, LevelGesture.brightnessFromSystem(255), 0.001f)
        // 国产 OEM 1023 / 4095 档位按真实上限映射，不瞬间拉满 100%
        assertEquals(0.5f, LevelGesture.brightnessFromSystem(512, 1023), 0.002f)
        assertEquals(0.5f, LevelGesture.brightnessFromSystem(2048, 4095), 0.002f)
        // 即使资源上限读不到（回落 255），超出 255 的原始值也按常见 OEM 档位推断
        assertEquals(0.5f, LevelGesture.brightnessFromSystem(512, 255), 0.002f)
        assertEquals(0.5f, LevelGesture.brightnessFromSystem(2048, 255), 0.002f)
    }

    @Test
    fun motionScaledDurationClampsProportionally() {
        assertEquals(260L, Motion.scaledDuration(260L, 1f))
        assertEquals(130L, Motion.scaledDuration(260L, 0.5f))
        assertEquals(100L, Motion.scaledDuration(260L, 0.1f))
        assertEquals(100L, Motion.scaledDuration(260L, 0f))
        assertEquals(80L, Motion.scaledDuration(80L, 0.2f))
    }
}
