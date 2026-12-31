package com.zentv.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.animation.LinearInterpolator
import java.util.IdentityHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Kubai 线性图标（24×24 网格）的图层类型：
 * - [LINE]：开放或闭合描边路径（线宽随字重调节，圆头圆角）；
 * - [SHELL]：外轮廓壳体（outline 态描边，filled 态实心填充并叠加等宽描边，保证内外两态视觉同大）；
 * - [SOLID]：实心点/小块（始终实心填充）。
 */
internal enum class KubaiLayerKind {
    LINE,
    SHELL,
    SOLID,
}

/** 单个矢量图层定义（普通类，避免 data class 合成方法膨胀）。 */
internal class KubaiLayerSpec(
    val key: String,
    val kind: KubaiLayerKind,
    val pathData: String,
)

/** Kubai 线性动效规格（1:1 对齐 kubai-line 阻尼弹簧数学模型）。 */
internal sealed interface KubaiEffect {
    val targets: List<String>

    class Rotate(
        override val targets: List<String> = emptyList(),
        val deg: Float = 360f,
        val ox: Float = 12f,
        val oy: Float = 12f,
        val dip: Float = 0f,
    ) : KubaiEffect

    class Keys(
        override val targets: List<String> = emptyList(),
        val ox: Float = 12f,
        val oy: Float = 12f,
        val x: FloatArray? = null,
        val y: FloatArray? = null,
        val r: FloatArray? = null,
        val s: FloatArray? = null,
        val sx: FloatArray? = null,
        val sy: FloatArray? = null,
        val a: FloatArray? = null,
        val durationMs: Int? = null,
        val staggerMs: Int = 70,
        val by: Boolean = false,
    ) : KubaiEffect

    class From(
        override val targets: List<String> = emptyList(),
        val ox: Float = 12f,
        val oy: Float = 12f,
        val x: Float? = null,
        val y: Float? = null,
        val r: Float? = null,
        val s: Float? = null,
        val sx: Float? = null,
        val sy: Float? = null,
        val a: Float? = null,
        val hz: Float = 2.2f,
        val z: Float = 0.55f,
        val delayMs: Int = 0,
        val staggerMs: Int = 80,
        val by: Boolean = false,
    ) : KubaiEffect

    class Beat(
        override val targets: List<String> = emptyList(),
        val ox: Float = 12f,
        val oy: Float = 12f,
        val amp: Float = 0.12f,
    ) : KubaiEffect

    class Draw(
        override val targets: List<String> = emptyList(),
        val staggerMs: Int = 150,
    ) : KubaiEffect

    class Shake(
        override val targets: List<String> = emptyList(),
        val x: Float = 0.7f,
        val durationMs: Int = 520,
    ) : KubaiEffect

    class Variable(
        override val targets: List<String> = emptyList(),
        val iterative: Boolean = false,
        val stepMs: Int = 160,
        val loop: Boolean = true,
    ) : KubaiEffect
}

/** 一个 Kubai 线性图标的完整矢量与动效定义。 */
internal class KubaiIconSpec(
    val name: String,
    val layers: List<KubaiLayerSpec>,
    val fx: List<KubaiEffect> = emptyList(),
    val enter: List<KubaiEffect> = emptyList(),
)

/** 绘制期复用的单图层姿态（零分配）。 */
internal class KubaiPose {
    var x: Float = 0f
    var y: Float = 0f
    var r: Float = 0f
    var s: Float = 1f
    var sx: Float = 1f
    var sy: Float = 1f
    var alpha: Float = 1f
    var drawFraction: Float = 1f
    var ox: Float = 12f
    var oy: Float = 12f

    fun reset() {
        x = 0f
        y = 0f
        r = 0f
        s = 1f
        sx = 1f
        sy = 1f
        alpha = 1f
        drawFraction = 1f
        ox = 12f
        oy = 12f
    }
}

/**
 * Kubai 阻尼弹簧动效数学引擎（纯 JVM 可测，不依赖 Android 框架）。
 */
internal object KubaiMotion {
    private const val TAU = 2.0 * PI
    private const val KEY_SEG_MS = 150
    private const val KEY_HOME_SEC = 0.42
    private const val VARIABLE_DIM = 0.25f

    /** 单次脉冲阻尼弹簧：从 0 冲高到峰值 1，再轻微过冲衰减归零。 */
    fun impulse(tSec: Double, hz: Double = 1.8, z: Double = 0.42): Double {
        if (tSec <= 0.0) return 0.0
        val w = TAU * hz
        val wd = w * sqrt(1.0 - z * z)
        val tp = atan2(wd, z * w) / wd
        val peak = exp(-z * w * tp) * sin(wd * tp)
        if (peak == 0.0) return 0.0
        return (exp(-z * w * tSec) * sin(wd * tSec)) / peak
    }

    /** 归位阻尼弹簧：从 1 带着轻微自然过冲衰减回 0。 */
    fun settle(tSec: Double, hz: Double = 2.2, z: Double = 0.55): Double {
        if (tSec <= 0.0) return 1.0
        val w = TAU * hz
        val wd = w * sqrt(1.0 - z * z)
        return exp(-z * w * tSec) * (cos(wd * tSec) + ((z * w) / wd) * sin(wd * tSec))
    }

    fun easeOut(u: Double): Double {
        val c = u.coerceIn(0.0, 1.0)
        return 1.0 - (1.0 - c).pow(3.0)
    }

    fun inOut(u: Double): Double {
        val c = u.coerceIn(0.0, 1.0)
        return if (c < 0.5) 4.0 * c * c * c else 1.0 - (-2.0 * c + 2.0).pow(3.0) / 2.0
    }

    fun effectDurationMs(effect: KubaiEffect): Int {
        val groupCount = effect.targets.size.coerceAtLeast(1)
        return when (effect) {
            is KubaiEffect.Rotate -> if (abs(effect.deg) >= 180f) 1050 else 820
            is KubaiEffect.Beat -> 760
            is KubaiEffect.Shake -> effect.durationMs
            is KubaiEffect.Draw -> 380 + (groupCount - 1) * effect.staggerMs + 40
            is KubaiEffect.Variable -> 120 + groupCount * effect.stepMs + 460
            is KubaiEffect.From -> {
                val stagger = if (effect.by) (groupCount - 1) * effect.staggerMs else 0
                760 + effect.delayMs + stagger
            }

            is KubaiEffect.Keys -> {
                val fixed = effect.durationMs
                if (fixed != null) {
                    fixed + (KEY_HOME_SEC * 1000.0).roundToInt()
                } else {
                    val count = maxKeyCount(effect)
                    190 + (count - 1) * KEY_SEG_MS + (KEY_HOME_SEC * 1000.0).roundToInt() + if (effect.by) 70 else 0
                }
            }
        }
    }

    fun totalDurationMs(effects: List<KubaiEffect>): Int {
        var maxMs = 0
        for (effect in effects) {
            val d = effectDurationMs(effect)
            if (d > maxMs) maxMs = d
        }
        return maxMs
    }

    fun isLooping(effects: List<KubaiEffect>): Boolean =
        effects.any { it is KubaiEffect.Variable && it.loop }

    /** 计算某一时刻 [tMs] 指定图层 [layerKey] 的合并姿态并写入 [out]。 */
    fun evalLayer(
        effects: List<KubaiEffect>,
        tMs: Float,
        layerKey: String,
        out: KubaiPose,
    ) {
        out.reset()
        for (effect in effects) {
            val matchIndex = matchTargetIndex(effect, layerKey)
            if (matchIndex < 0) continue
            val groupCount = effect.targets.size.coerceAtLeast(1)
            applyEffect(effect, tMs.toDouble(), matchIndex, groupCount, out)
        }
    }

    private fun matchTargetIndex(effect: KubaiEffect, layerKey: String): Int {
        val targets = effect.targets
        if (targets.isEmpty()) return 0
        for ((index, target) in targets.withIndex()) {
            if (target == "all" || target == layerKey) return index
        }
        return -1
    }

    private fun applyEffect(
        effect: KubaiEffect,
        tMs: Double,
        groupIndex: Int,
        groupCount: Int,
        out: KubaiPose,
    ) {
        when (effect) {
            is KubaiEffect.Rotate -> {
                val u = tMs / 1000.0
                val big = abs(effect.deg) >= 180f
                val len = if (big) 1050.0 else 820.0
                val hz = if (big) 1.25 else 1.9
                val z = if (big) 0.62 else 0.5
                out.r += (effect.deg * (1.0 - settle(u, hz, z))).toFloat()
                if (effect.dip > 0f) {
                    val dipScale = 1.0 - effect.dip * (tMs / 50.0).coerceIn(0.0, 1.0) *
                        ((len - tMs) / 260.0).coerceIn(0.0, 1.0)
                    out.s *= dipScale.toFloat()
                }
                out.ox = effect.ox
                out.oy = effect.oy
            }

            is KubaiEffect.Beat -> {
                val b0 = beatPulse(tMs, 0.0)
                val b1 = beatPulse(tMs, 240.0)
                val tail = max(0.0, impulse((tMs - 420.0) / 1000.0, 3.0, 0.5))
                out.s *= (1.0 + effect.amp * b0 + effect.amp * 0.7 * b1 + 0.015 * tail).toFloat()
                out.ox = effect.ox
                out.oy = effect.oy
            }

            is KubaiEffect.Shake -> {
                val u = (tMs / effect.durationMs.toDouble()).coerceIn(0.0, 1.0)
                out.x += (effect.x * sin(TAU * 7.0 * u) * sin(PI * u)).toFloat()
            }

            is KubaiEffect.Draw -> {
                val u = (tMs - groupIndex * effect.staggerMs.toDouble()) / 380.0
                out.drawFraction = min(out.drawFraction, easeOut(u).toFloat())
            }

            is KubaiEffect.Variable -> {
                val step = effect.stepMs.toDouble()
                val period = 120.0 + groupCount * step + 460.0
                val q = tMs % period
                val a = if (q < 120.0) {
                    1.0 - (1.0 - VARIABLE_DIM) * (q / 120.0).coerceIn(0.0, 1.0)
                } else {
                    val on = q - 120.0 - groupIndex * step
                    if (!effect.iterative) {
                        if (on < 0.0) VARIABLE_DIM.toDouble() else VARIABLE_DIM + (1.0 - VARIABLE_DIM) * (on / 120.0).coerceIn(0.0, 1.0)
                    } else {
                        val lit = when {
                            on < 0.0 -> 0.0
                            on < step * 1.5 -> (on / 120.0).coerceIn(0.0, 1.0)
                            else -> 1.0 - ((on - step * 1.5) / 120.0).coerceIn(0.0, 1.0)
                        }
                        val end = period - 140.0
                        val tail = if (q > end) ((q - end) / 120.0).coerceIn(0.0, 1.0) else 0.0
                        VARIABLE_DIM + (1.0 - VARIABLE_DIM) * max(lit, tail)
                    }
                }
                out.alpha *= a.toFloat().coerceIn(0f, 1f)
            }

            is KubaiEffect.From -> {
                val delay = effect.delayMs + if (effect.by) groupIndex * effect.staggerMs else 0
                val u = (tMs - delay.toDouble()) / 1000.0
                val k = settle(max(u, 0.0), effect.hz.toDouble(), effect.z.toDouble())
                effect.x?.let { out.x += (it * k).toFloat() }
                effect.y?.let { out.y += (it * k).toFloat() }
                effect.r?.let { out.r += (it * k).toFloat() }
                effect.s?.let { out.s *= (1.0 + (it - 1.0) * k).toFloat() }
                effect.sx?.let { out.sx *= (1.0 + (it - 1.0) * k).toFloat() }
                effect.sy?.let { out.sy *= (1.0 + (it - 1.0) * k).toFloat() }
                effect.a?.let { out.alpha *= (it + (1.0 - it) * easeOut(u / 0.18)).toFloat().coerceIn(0f, 1f) }
                out.ox = effect.ox
                out.oy = effect.oy
            }

            is KubaiEffect.Keys -> {
                val localT = tMs - if (effect.by) groupIndex * effect.staggerMs.toDouble() else 0.0
                val count = maxKeyCount(effect)
                val go = (effect.durationMs ?: (190 + (count - 1) * KEY_SEG_MS)).toDouble()
                effect.x?.let { out.x += evalKeyTrack(it, 0.0, localT, go, isAlpha = false).toFloat() }
                effect.y?.let { out.y += evalKeyTrack(it, 0.0, localT, go, isAlpha = false).toFloat() }
                effect.r?.let { out.r += evalKeyTrack(it, 0.0, localT, go, isAlpha = false).toFloat() }
                effect.s?.let { out.s *= evalKeyTrack(it, 1.0, localT, go, isAlpha = false).toFloat() }
                effect.sx?.let { out.sx *= evalKeyTrack(it, 1.0, localT, go, isAlpha = false).toFloat() }
                effect.sy?.let { out.sy *= evalKeyTrack(it, 1.0, localT, go, isAlpha = false).toFloat() }
                effect.a?.let { out.alpha *= evalKeyTrack(it, 1.0, localT, go, isAlpha = true).toFloat().coerceIn(0f, 1f) }
                out.ox = effect.ox
                out.oy = effect.oy
            }
        }
    }

    private fun beatPulse(tMs: Double, centerMs: Double): Double {
        val u = (tMs - centerMs) / 200.0
        if (u <= 0.0 || u >= 1.0) return 0.0
        val s = sin(PI * u)
        return s * s
    }

    private fun maxKeyCount(effect: KubaiEffect.Keys): Int = maxOf(
        1,
        effect.x?.size ?: 0,
        effect.y?.size ?: 0,
        effect.r?.size ?: 0,
        effect.s?.size ?: 0,
        effect.sx?.size ?: 0,
        effect.sy?.size ?: 0,
        effect.a?.size ?: 0,
    )

    private fun evalKeyTrack(
        values: FloatArray,
        rest: Double,
        tMs: Double,
        goMs: Double,
        isAlpha: Boolean,
    ): Double {
        if (values.isEmpty() || tMs <= 0.0) return rest
        val last = values[values.lastIndex].toDouble()
        if (tMs >= goMs) {
            return if (isAlpha) {
                last + (rest - last) * easeOut((tMs - goMs) / (KEY_HOME_SEC * 600.0))
            } else {
                rest + (last - rest) * settle((tMs - goMs) / 1000.0)
            }
        }
        val n = values.size
        val seg = goMs / n
        var a = min(n - 1, floor(tMs / seg).toInt())
        var b = a + 1
        fun pt(index: Int): Double = if (index == 0) rest else values[index - 1].toDouble()
        fun way(index: Int): Double = sign(pt(index + 1) - pt(index))
        val d = way(a)
        if (d != 0.0) {
            while (a > 0 && way(a - 1) == d) a--
            while (b < n && way(b) == d) b++
        }
        val u = (tMs - a * seg) / ((b - a) * seg)
        val eased = if (a == 0) easeOut(u) else inOut(u)
        return pt(a) + (pt(b) - pt(a)) * eased
    }
}

/** 轻量路径写入接口，用于解耦纯 JVM 单元测试与 Android [Path]。 */
internal interface KubaiPathSink {
    fun moveTo(x: Float, y: Float)
    fun lineTo(x: Float, y: Float)
    fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float)
    fun close()
}

/**
 * 零依赖标准 SVG Path `d` 解析器（支持 `M/m L/l H/h V/v C/c A/a Z/z`），
 * 椭圆弧按 W3C SVG 1.1 F.6.5/F.6.6 规范精确转为 1~4 段三次贝塞尔曲线，
 * 既可纯 JVM 单元测试，也保证各版本 Android [PathMeasure] 对弧线路径的截取完全一致。
 */
internal object KubaiPathParser {
    fun parse(data: String, sink: KubaiPathSink) {
        var pos = 0
        val len = data.length
        var cmd = '\u0000'
        var cx = 0.0
        var cy = 0.0
        var sx = 0.0
        var sy = 0.0

        fun skipSeparators() {
            while (pos < len) {
                val ch = data[pos]
                if (ch == ' ' || ch == ',' || ch == '\t' || ch == '\n' || ch == '\r') pos++ else break
            }
        }

        fun hasNumber(): Boolean {
            skipSeparators()
            if (pos >= len) return false
            val ch = data[pos]
            return ch in '0'..'9' || ch == '-' || ch == '+' || ch == '.'
        }

        fun nextDouble(): Double {
            skipSeparators()
            val start = pos
            if (pos < len && (data[pos] == '-' || data[pos] == '+')) pos++
            while (pos < len && data[pos] in '0'..'9') pos++
            if (pos < len && data[pos] == '.') {
                pos++
                while (pos < len && data[pos] in '0'..'9') pos++
            }
            if (pos < len && (data[pos] == 'e' || data[pos] == 'E')) {
                pos++
                if (pos < len && (data[pos] == '-' || data[pos] == '+')) pos++
                while (pos < len && data[pos] in '0'..'9') pos++
            }
            if (pos == start) return 0.0
            return data.substring(start, pos).toDouble()
        }

        fun nextFlag(): Boolean {
            skipSeparators()
            if (pos >= len) return false
            val ch = data[pos++]
            return ch == '1'
        }

        while (true) {
            skipSeparators()
            if (pos >= len) break
            val ch = data[pos]
            if (ch in 'A'..'Z' || ch in 'a'..'z') {
                cmd = ch
                pos++
            }
            when (cmd) {
                'M', 'm' -> {
                    val rel = cmd == 'm'
                    var first = true
                    while (hasNumber()) {
                        val nx = nextDouble() + if (rel) cx else 0.0
                        val ny = nextDouble() + if (rel) cy else 0.0
                        if (first) {
                            sink.moveTo(nx.toFloat(), ny.toFloat())
                            sx = nx
                            sy = ny
                            first = false
                        } else {
                            sink.lineTo(nx.toFloat(), ny.toFloat())
                        }
                        cx = nx
                        cy = ny
                    }
                    cmd = if (rel) 'l' else 'L'
                }

                'L', 'l' -> {
                    val rel = cmd == 'l'
                    while (hasNumber()) {
                        val nx = nextDouble() + if (rel) cx else 0.0
                        val ny = nextDouble() + if (rel) cy else 0.0
                        sink.lineTo(nx.toFloat(), ny.toFloat())
                        cx = nx
                        cy = ny
                    }
                }

                'H', 'h' -> {
                    val rel = cmd == 'h'
                    while (hasNumber()) {
                        val nx = nextDouble() + if (rel) cx else 0.0
                        sink.lineTo(nx.toFloat(), cy.toFloat())
                        cx = nx
                    }
                }

                'V', 'v' -> {
                    val rel = cmd == 'v'
                    while (hasNumber()) {
                        val ny = nextDouble() + if (rel) cy else 0.0
                        sink.lineTo(cx.toFloat(), ny.toFloat())
                        cy = ny
                    }
                }

                'C', 'c' -> {
                    val rel = cmd == 'c'
                    while (hasNumber()) {
                        val ox = if (rel) cx else 0.0
                        val oy = if (rel) cy else 0.0
                        val x1 = nextDouble() + ox
                        val y1 = nextDouble() + oy
                        val x2 = nextDouble() + ox
                        val y2 = nextDouble() + oy
                        val x3 = nextDouble() + ox
                        val y3 = nextDouble() + oy
                        sink.cubicTo(
                            x1.toFloat(),
                            y1.toFloat(),
                            x2.toFloat(),
                            y2.toFloat(),
                            x3.toFloat(),
                            y3.toFloat(),
                        )
                        cx = x3
                        cy = y3
                    }
                }

                'A', 'a' -> {
                    val rel = cmd == 'a'
                    while (hasNumber()) {
                        val rx = nextDouble()
                        val ry = nextDouble()
                        val rotDeg = nextDouble()
                        val largeArc = nextFlag()
                        val sweep = nextFlag()
                        val nx = nextDouble() + if (rel) cx else 0.0
                        val ny = nextDouble() + if (rel) cy else 0.0
                        arcToCubics(sink, cx, cy, nx, ny, rx, ry, rotDeg, largeArc, sweep)
                        cx = nx
                        cy = ny
                    }
                }

                'Z', 'z' -> {
                    sink.close()
                    cx = sx
                    cy = sy
                }

                else -> break
            }
        }
    }

    /** W3C SVG 1.1 F.6.5/F.6.6：端点参数化椭圆弧转中心参数化并按 ≤90° 分段生成三次贝塞尔。 */
    private fun arcToCubics(
        sink: KubaiPathSink,
        x0: Double,
        y0: Double,
        x1: Double,
        y1: Double,
        rxIn: Double,
        ryIn: Double,
        rotDeg: Double,
        largeArc: Boolean,
        sweep: Boolean,
    ) {
        if (x0 == x1 && y0 == y1) return
        var rx = abs(rxIn)
        var ry = abs(ryIn)
        if (rx < 1e-6 || ry < 1e-6) {
            sink.lineTo(x1.toFloat(), y1.toFloat())
            return
        }
        val phi = rotDeg * PI / 180.0
        val cosPhi = cos(phi)
        val sinPhi = sin(phi)
        val dx2 = (x0 - x1) * 0.5
        val dy2 = (y0 - y1) * 0.5
        val x1p = cosPhi * dx2 + sinPhi * dy2
        val y1p = -sinPhi * dx2 + cosPhi * dy2

        var rxSq = rx * rx
        var rySq = ry * ry
        val x1pSq = x1p * x1p
        val y1pSq = y1p * y1p
        val lambda = x1pSq / rxSq + y1pSq / rySq
        if (lambda > 1.0) {
            val scale = sqrt(lambda)
            rx *= scale
            ry *= scale
            rxSq = rx * rx
            rySq = ry * ry
        }

        val num = max(0.0, rxSq * rySq - rxSq * y1pSq - rySq * x1pSq)
        val den = rxSq * y1pSq + rySq * x1pSq
        if (den < 1e-12) {
            sink.lineTo(x1.toFloat(), y1.toFloat())
            return
        }
        val coef = (if (largeArc == sweep) -1.0 else 1.0) * sqrt(num / den)
        val cxp = coef * (rx * y1p / ry)
        val cyp = coef * (-ry * x1p / rx)
        val cx = cosPhi * cxp - sinPhi * cyp + (x0 + x1) * 0.5
        val cy = sinPhi * cxp + cosPhi * cyp + (y0 + y1) * 0.5

        val ux = (x1p - cxp) / rx
        val uy = (y1p - cyp) / ry
        val vx = (-x1p - cxp) / rx
        val vy = (-y1p - cyp) / ry
        val theta1 = vectorAngle(1.0, 0.0, ux, uy)
        var dTheta = vectorAngle(ux, uy, vx, vy)
        if (!sweep && dTheta > 0.0) dTheta -= 2.0 * PI
        if (sweep && dTheta < 0.0) dTheta += 2.0 * PI

        val segments = max(1, ceil(abs(dTheta) / (PI * 0.5)).toInt())
        val step = dTheta / segments
        val alpha = (4.0 / 3.0) * tan(step * 0.25)

        var angle = theta1
        var cosA = cos(angle)
        var sinA = sin(angle)
        for (seg in 0 until segments) {
            val nextAngle = angle + step
            val cosB = cos(nextAngle)
            val sinB = sin(nextAngle)

            val e1x = cosA - alpha * sinA
            val e1y = sinA + alpha * cosA
            val e2x = cosB + alpha * sinB
            val e2y = sinB - alpha * cosB

            val c1x = cx + rx * cosPhi * e1x - ry * sinPhi * e1y
            val c1y = cy + rx * sinPhi * e1x + ry * cosPhi * e1y
            val c2x = cx + rx * cosPhi * e2x - ry * sinPhi * e2y
            val c2y = cy + rx * sinPhi * e2x + ry * cosPhi * e2y
            val ex = if (seg == segments - 1) x1 else cx + rx * cosPhi * cosB - ry * sinPhi * sinB
            val ey = if (seg == segments - 1) y1 else cy + rx * sinPhi * cosB + ry * cosPhi * sinB

            sink.cubicTo(
                c1x.toFloat(),
                c1y.toFloat(),
                c2x.toFloat(),
                c2y.toFloat(),
                ex.toFloat(),
                ey.toFloat(),
            )
            angle = nextAngle
            cosA = cosB
            sinA = sinB
        }
    }

    private fun vectorAngle(ux: Double, uy: Double, vx: Double, vy: Double): Double {
        val len = hypot(ux, uy) * hypot(vx, vy)
        if (len < 1e-12) return 0.0
        val dot = ((ux * vx + uy * vy) / len).coerceIn(-1.0, 1.0)
        val sign = if (ux * vy - uy * vx < 0.0) -1.0 else 1.0
        return sign * acos(dot)
    }

    fun toAndroidPath(data: String): Path {
        val path = Path()
        parse(
            data,
            object : KubaiPathSink {
                override fun moveTo(x: Float, y: Float) = path.moveTo(x, y)
                override fun lineTo(x: Float, y: Float) = path.lineTo(x, y)
                override fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) =
                    path.cubicTo(x1, y1, x2, y2, x3, y3)

                override fun close() = path.close()
            },
        )
        return path
    }
}

/**
 * 原生 Kubai 线性矢量图标视图：
 * - 直接按 24×24 网格渲染 [KubaiIconSpec]，无第三方库、无 WebView、绘制期零分配；
 * - 内置 1:1 Kubai 阻尼弹簧动效引擎，在遥控器焦点/点击/状态切换时播放，静息零开销；
 * - 支持 outline / filled 双态、实时换色（联动 OKLCH 深浅主题）以及视频叠加暗影。
 */
internal open class KubaiIconView(
    context: Context,
    spec: KubaiIconSpec,
    strokeUnits: Float = DEFAULT_STROKE_UNITS,
) : View(context) {

    private class CompiledLayer(
        val spec: KubaiLayerSpec,
        val path: Path,
        val totalLength: Float,
    )

    private var iconSpec: KubaiIconSpec = spec
    private var compiledLayers: List<CompiledLayer> = compiledLayersFor(spec)
    private var strokeUnitsValue: Float = strokeUnits
    private var iconColor: Int = Color.WHITE
    private var filled: Boolean = false
    private var shadowColor: Int = Color.TRANSPARENT
    private var shadowExtraStrokeUnits: Float = 0f

    private var activeEffects: List<KubaiEffect> = emptyList()
    private var animTimeMs: Float = 0f
    private var animator: ValueAnimator? = null

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fillAndStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val poseScratch = KubaiPose()
    private val partialPathScratch = Path()
    private val measureScratch = PathMeasure()

    fun setIcon(spec: KubaiIconSpec) {
        if (iconSpec === spec) return
        stopAnimation()
        iconSpec = spec
        compiledLayers = compiledLayersFor(spec)
        invalidate()
    }

    fun setColor(color: Int) {
        if (iconColor == color) return
        iconColor = color
        invalidate()
    }

    fun setFilled(value: Boolean) {
        if (filled == value) return
        filled = value
        invalidate()
    }

    fun setStrokeUnits(units: Float) {
        if (strokeUnitsValue == units) return
        strokeUnitsValue = units
        invalidate()
    }

    /** 给叠加在亮暗视频画面上的图标加一层柔和暗影描边（默认关闭）。 */
    fun setShadow(color: Int, extraStrokeUnits: Float) {
        shadowColor = color
        shadowExtraStrokeUnits = extraStrokeUnits
        invalidate()
    }

    /** 播放图标的交互动效（[KubaiIconSpec.fx]）。 */
    fun play() {
        startEffects(iconSpec.fx)
    }

    /** 播放图标的入场动效（优先 [KubaiIconSpec.enter]，缺失时回退 [KubaiIconSpec.fx]）。 */
    fun playEnter() {
        val effects = iconSpec.enter.ifEmpty { iconSpec.fx }
        startEffects(effects)
    }

    fun stopAnimation() {
        animator?.cancel()
        animator = null
        if (activeEffects.isNotEmpty() || animTimeMs != 0f) {
            activeEffects = emptyList()
            animTimeMs = 0f
            invalidate()
        }
    }

    private fun startEffects(effects: List<KubaiEffect>) {
        if (effects.isEmpty() || !areAnimatorsEnabled()) {
            stopAnimation()
            return
        }
        val durationMs = KubaiMotion.totalDurationMs(effects)
        if (durationMs <= 0) return
        val looping = KubaiMotion.isLooping(effects)
        animator?.cancel()
        activeEffects = effects
        animTimeMs = 0f
        animator = ValueAnimator.ofFloat(0f, durationMs.toFloat()).apply {
            duration = durationMs.toLong()
            interpolator = LinearInterpolator()
            repeatCount = if (looping) ValueAnimator.INFINITE else 0
            addUpdateListener { a ->
                animTimeMs = a.animatedValue as Float
                invalidate()
            }
            if (!looping) {
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (animator === animation) {
                            animator = null
                            activeEffects = emptyList()
                            animTimeMs = 0f
                            invalidate()
                        }
                    }
                })
            }
            start()
        }
    }

    private fun areAnimatorsEnabled(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return ValueAnimator.areAnimatorsEnabled()
        }
        val scale = try {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        } catch (_: Exception) {
            1f
        }
        return scale > 0f
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    /** 子类（如收藏星标光环）可在图标主体下方叠加辅助视觉层。 */
    protected open fun onDrawUnderlay(canvas: Canvas) = Unit

    override fun onDraw(canvas: Canvas) {
        onDrawUnderlay(canvas)
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        if (availW <= 0f || availH <= 0f) return
        val side = min(availW, availH)
        val scale = side / GRID_SIZE
        val originX = paddingLeft + (availW - side) * 0.5f
        val originY = paddingTop + (availH - side) * 0.5f

        val baseAlpha = Color.alpha(iconColor)
        val rgbColor = iconColor and 0x00FFFFFF
        val hasShadow = Color.alpha(shadowColor) > 0 && shadowExtraStrokeUnits > 0f
        val animating = activeEffects.isNotEmpty()

        strokePaint.strokeWidth = strokeUnitsValue
        fillAndStrokePaint.strokeWidth = strokeUnitsValue
        if (hasShadow) {
            shadowPaint.strokeWidth = strokeUnitsValue + shadowExtraStrokeUnits
        }

        canvas.save()
        canvas.translate(originX, originY)
        canvas.scale(scale, scale)

        for (layer in compiledLayers) {
            if (animating) {
                KubaiMotion.evalLayer(activeEffects, animTimeMs, layer.spec.key, poseScratch)
            } else {
                poseScratch.reset()
            }
            val effectiveAlpha = (baseAlpha * poseScratch.alpha).roundToInt().coerceIn(0, 255)
            if (effectiveAlpha <= 0) continue

            val drawPath = resolveDrawPath(layer, poseScratch.drawFraction) ?: continue

            val hasTransform = poseScratch.x != 0f ||
                poseScratch.y != 0f ||
                poseScratch.r != 0f ||
                poseScratch.s != 1f ||
                poseScratch.sx != 1f ||
                poseScratch.sy != 1f

            if (hasTransform) {
                canvas.save()
                val ox = poseScratch.ox
                val oy = poseScratch.oy
                canvas.translate(poseScratch.x + ox, poseScratch.y + oy)
                if (poseScratch.r != 0f) canvas.rotate(poseScratch.r)
                val sx = poseScratch.s * poseScratch.sx
                val sy = poseScratch.s * poseScratch.sy
                if (sx != 1f || sy != 1f) canvas.scale(sx, sy)
                canvas.translate(-ox, -oy)
            }

            if (hasShadow && layer.spec.kind != KubaiLayerKind.SOLID) {
                val shadowAlpha = (Color.alpha(shadowColor) * poseScratch.alpha).roundToInt().coerceIn(0, 255)
                shadowPaint.color = (shadowAlpha shl 24) or (shadowColor and 0x00FFFFFF)
                canvas.drawPath(drawPath, shadowPaint)
            }

            val layerColor = (effectiveAlpha shl 24) or rgbColor
            when {
                layer.spec.kind == KubaiLayerKind.SOLID -> {
                    fillPaint.color = layerColor
                    canvas.drawPath(drawPath, fillPaint)
                }

                filled && layer.spec.kind == KubaiLayerKind.SHELL -> {
                    fillAndStrokePaint.color = layerColor
                    canvas.drawPath(drawPath, fillAndStrokePaint)
                }

                else -> {
                    strokePaint.color = layerColor
                    canvas.drawPath(drawPath, strokePaint)
                }
            }

            if (hasTransform) {
                canvas.restore()
            }
        }

        canvas.restore()
    }

    private fun resolveDrawPath(layer: CompiledLayer, fraction: Float): Path? {
        if (fraction >= 0.999f) return layer.path
        if (fraction <= 0.01f || layer.totalLength <= 0f) return null
        partialPathScratch.reset()
        var remaining = layer.totalLength * fraction
        measureScratch.setPath(layer.path, false)
        do {
            val segLen = measureScratch.length
            if (segLen > 0f) {
                if (remaining >= segLen) {
                    measureScratch.getSegment(0f, segLen, partialPathScratch, true)
                    remaining -= segLen
                } else {
                    measureScratch.getSegment(0f, remaining, partialPathScratch, true)
                    break
                }
            }
        } while (remaining > 0f && measureScratch.nextContour())
        return partialPathScratch
    }

    companion object {
        const val GRID_SIZE = 24f
        const val DEFAULT_STROKE_UNITS = 2f

        /** 按图标单例共享只读矢量 Path 与长度缓存，避免 9 槽收藏星等重复解析同一路径。 */
        private val compiledCache = IdentityHashMap<KubaiIconSpec, List<CompiledLayer>>()

        private fun compiledLayersFor(spec: KubaiIconSpec): List<CompiledLayer> =
            synchronized(compiledCache) {
                compiledCache.getOrPut(spec) { compileLayers(spec) }
            }

        private fun compileLayers(spec: KubaiIconSpec): List<CompiledLayer> {
            val pm = PathMeasure()
            return spec.layers.map { layer ->
                val path = KubaiPathParser.toAndroidPath(layer.pathData)
                var total = 0f
                pm.setPath(path, false)
                do {
                    total += pm.length
                } while (pm.nextContour())
                CompiledLayer(layer, path, total)
            }
        }
    }
}
