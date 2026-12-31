package com.zentv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class KubaiIconTest {

    @Test
    fun allBuiltInIconsParseCleanlyWithinCanvasBounds() {
        assertEquals(17, KubaiIcons.ALL.size)
        val seenNames = HashSet<String>()
        for (icon in KubaiIcons.ALL) {
            assertTrue("duplicate icon name: ${icon.name}", seenNames.add(icon.name))
            assertTrue("icon ${icon.name} has no layers", icon.layers.isNotEmpty())
            val layerKeys = icon.layers.map { it.key }.toSet()
            for (layer in icon.layers) {
                val stats = parseStats(layer.pathData)
                assertTrue("${icon.name}/${layer.key} emitted no commands", stats.commands > 0)
                assertTrue("${icon.name}/${layer.key} has NaN or Infinite coordinate", stats.allFinite)
                assertTrue(
                    "${icon.name}/${layer.key} x out of 24x24 grid: [${stats.minX}, ${stats.maxX}]",
                    stats.minX >= 0f && stats.maxX <= 24.5f,
                )
                assertTrue(
                    "${icon.name}/${layer.key} y out of 24x24 grid: [${stats.minY}, ${stats.maxY}]",
                    stats.minY >= 0f && stats.maxY <= 24.5f,
                )
            }
            for (effect in icon.fx + icon.enter) {
                for (target in effect.targets) {
                    assertTrue(
                        "${icon.name} references missing layer '$target'",
                        target == "all" || target in layerKeys,
                    )
                }
            }
        }
    }

    @Test
    fun ellipticalArcConversionEndsOnTargetAndMatchesCircleBounds() {
        val ring = parseStats("M2 12A10 10 0 1 1 22 12A10 10 0 1 1 2 12Z")
        assertTrue(ring.allFinite)
        assertTrue("circle arc should emit cubic curves", ring.cubics >= 4)
        assertEquals(2f, ring.minX, 0.05f)
        assertEquals(22f, ring.maxX, 0.05f)
        assertEquals(2f, ring.minY, 0.05f)
        assertEquals(22f, ring.maxY, 0.05f)
    }

    @Test
    fun motionSpringsStartAndSettleAccurately() {
        assertEquals(0.0, KubaiMotion.impulse(0.0), 1e-6)
        assertTrue("impulse should peak near 1", KubaiMotion.impulse(0.12) > 0.5)
        assertTrue("impulse should decay close to 0", abs(KubaiMotion.impulse(2.0)) < 0.01)

        assertEquals(1.0, KubaiMotion.settle(0.0), 1e-6)
        assertTrue("settle should decay close to 0", abs(KubaiMotion.settle(1.5)) < 0.01)
    }

    @Test
    fun starRotateAndKeysMotionMovesThenSettles() {
        val pose = KubaiPose()
        val duration = KubaiMotion.totalDurationMs(KubaiIcons.STAR.fx)
        assertTrue(duration >= 700)

        KubaiMotion.evalLayer(KubaiIcons.STAR.fx, 180f, "star", pose)
        assertTrue("star should rotate during animation", pose.r > 20f)
        assertTrue("star should scale during animation", pose.s != 1f)

        KubaiMotion.evalLayer(KubaiIcons.STAR.fx, duration.toFloat(), "star", pose)
        assertEquals(72f, pose.r, 1.5f)
        assertEquals(1f, pose.s, 0.03f)
    }

    @Test
    fun drawEffectRevealsLayersInStaggeredOrder() {
        val pose = KubaiPose()
        val fx = KubaiIcons.HD.fx
        KubaiMotion.evalLayer(fx, 120f, "h1", pose)
        val firstProgress = pose.drawFraction
        KubaiMotion.evalLayer(fx, 120f, "d", pose)
        val lastProgress = pose.drawFraction
        assertTrue("h1 should draw ahead of d", firstProgress > lastProgress)
        assertEquals(0f, lastProgress, 1e-5f)

        KubaiMotion.evalLayer(fx, KubaiMotion.totalDurationMs(fx).toFloat(), "d", pose)
        assertEquals(1f, pose.drawFraction, 1e-5f)
    }

    @Test
    fun variableEffectLoopsOnlyForLoadingCalendar() {
        assertTrue(KubaiMotion.isLooping(KubaiIcons.CALENDAR_DAYS.fx))
        assertTrue(KubaiMotion.isLooping(KubaiIcons.LOADER.fx))
        assertFalse(KubaiMotion.isLooping(KubaiIcons.STAR.fx))
        assertFalse(KubaiMotion.isLooping(KubaiIcons.PAUSE.fx))
        assertFalse(KubaiMotion.isLooping(KubaiIcons.DOWNLOAD.fx))

        val speaker = parseStats(KubaiIcons.VOLUME_SPEAKER_PATH)
        assertTrue(speaker.allFinite && speaker.commands > 0)
        assertTrue(speaker.minX >= 0f && speaker.maxX <= 24.5f)
        assertTrue(speaker.minY >= 0f && speaker.maxY <= 24.5f)

        assertEquals(KubaiLayerKind.SOLID, KubaiIcons.CONTRAST.layers.first { it.key == "half" }.kind)

        val pose = KubaiPose()
        KubaiMotion.evalLayer(KubaiIcons.CALENDAR_DAYS.fx, 150f, "d0", pose)
        val d0Alpha = pose.alpha
        KubaiMotion.evalLayer(KubaiIcons.CALENDAR_DAYS.fx, 150f, "d5", pose)
        val d5Alpha = pose.alpha
        assertTrue("d0 should light up before d5", d0Alpha > d5Alpha)
    }

    private class PathStats {
        var commands = 0
        var cubics = 0
        var allFinite = true
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY

        fun record(x: Float, y: Float) {
            if (!x.isFinite() || !y.isFinite()) {
                allFinite = false
                return
            }
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
    }

    private fun parseStats(pathData: String): PathStats {
        val stats = PathStats()
        KubaiPathParser.parse(
            pathData,
            object : KubaiPathSink {
                override fun moveTo(x: Float, y: Float) {
                    stats.commands++
                    stats.record(x, y)
                }

                override fun lineTo(x: Float, y: Float) {
                    stats.commands++
                    stats.record(x, y)
                }

                override fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
                    stats.commands++
                    stats.cubics++
                    stats.record(x1, y1)
                    stats.record(x2, y2)
                    stats.record(x3, y3)
                }

                override fun close() {
                    stats.commands++
                }
            },
        )
        return stats
    }
}
