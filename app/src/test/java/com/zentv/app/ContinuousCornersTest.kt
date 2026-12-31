package com.zentv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

class ContinuousCornersTest {

    @Test
    fun effectiveSmoothingCoversFullMidAndCapsuleRegimes() {
        // 常规卡片：短边半宽 >= LEAD_FACTOR * r -> 完整 Apple 连续圆角（1.0）
        assertEquals(1f, ContinuousCorners.effectiveSmoothing(200f, 80f, 12f), 1e-6f)
        // 精确临界点
        assertEquals(
            1f,
            ContinuousCorners.effectiveSmoothing(100f, 2f * 10f * ContinuousCorners.LEAD_FACTOR, 10f),
            1e-5f,
        )
        // 过渡区：r = 20, minHalf = 25 -> leadRatio = 1.25 ∈ (1, 1.5287)
        val mid = ContinuousCorners.effectiveSmoothing(100f, 50f, 20f)
        assertTrue("expected mid smoothing in (0, 1), got $mid", mid in 0.4f..0.55f)
        // 严格胶囊（height == 2 * r）与超大半径 -> 退化为标准半圆（0.0）
        assertEquals(0f, ContinuousCorners.effectiveSmoothing(200f, 48f, 24f), 1e-6f)
        assertEquals(0f, ContinuousCorners.effectiveSmoothing(200f, 36f, 24f), 1e-6f)
        // 零或非法尺寸
        assertEquals(0f, ContinuousCorners.effectiveSmoothing(0f, 50f, 12f), 1e-6f)
        assertEquals(0f, ContinuousCorners.effectiveSmoothing(50f, 50f, 0f), 1e-6f)
        assertEquals(0f, ContinuousCorners.effectiveSmoothing(50f, 50f, -4f), 1e-6f)
    }

    @Test
    fun fullContinuousCornerHasZeroStartCurvatureAndExactG1Join() {
        val c = FloatArray(9)
        assertTrue(ContinuousCorners.computeCornerControls(200f, 100f, 12f, c))
        val p0x = c[0]
        val p1x = c[1]
        val p2x = c[2]
        val p2y = c[3]
        val p3x = c[4]
        val p3y = c[5]
        val p4x = c[6]
        val p4y = c[7]
        val r = c[8]

        assertEquals(12f, r, 1e-6f)
        assertEquals(12f * ContinuousCorners.LEAD_FACTOR, p0x, 1e-4f)
        // P0、P1、P2 三点共线于 y = 0 -> 离开直边瞬间曲率严格为 0（G2 连续）
        assertEquals(0f, p2y, 1e-6f)
        assertTrue("control points must decrease toward corner", p0x > p1x && p1x > p2x && p2x > p3x)

        // G1 切线校验：P2 -> P3 与 P3 -> P4 方向完全一致
        val angIn = atan2((p3y - p2y).toDouble(), (p3x - p2x).toDouble())
        val angOut = atan2((p4y - p3y).toDouble(), (p4x - p3x).toDouble())
        assertEquals(angIn, angOut, 1e-4)

        // 中心段 t = 0.5（45° 对角点）到标准圆心 (r, r) 的距离与 r 高度一致
        val midX = 0.125f * p3x + 0.375f * p4x + 0.375f * p4y + 0.125f * p3y
        val midY = 0.125f * p3y + 0.375f * p4y + 0.375f * p4x + 0.125f * p3x
        val distToCenter = hypot((midX - r).toDouble(), (midY - r).toDouble())
        assertEquals(r.toDouble(), distToCenter, 0.02)
    }

    @Test
    fun allTransitionRatiosRemainTangentContinuousAndBounded() {
        val c = FloatArray(9)
        val w = 120f
        val h = 50f
        val minHalf = h * 0.5f
        for (radius in listOf(2f, 6f, 12f, 16f, 18f, 20f, 22f, 24f, 25f, 40f)) {
            assertTrue(ContinuousCorners.computeCornerControls(w, h, radius, c))
            val p0x = c[0]
            val p2x = c[2]
            val p2y = c[3]
            val p3x = c[4]
            val p3y = c[5]
            val p4x = c[6]
            val p4y = c[7]
            assertTrue("p0x=$p0x must not exceed minHalf=$minHalf for r=$radius", p0x <= minHalf + 1e-5f)
            val angIn = atan2((p3y - p2y).toDouble(), (p3x - p2x).toDouble())
            val angOut = atan2((p4y - p3y).toDouble(), (p4x - p3x).toDouble())
            assertTrue(
                "G1 tangent mismatch at r=$radius: ${abs(angIn - angOut)}",
                abs(angIn - angOut) < 1e-3,
            )
        }
        assertFalse(ContinuousCorners.computeCornerControls(w, h, 0f, c))
        assertFalse(ContinuousCorners.computeCornerControls(0f, h, 12f, c))
    }
}
