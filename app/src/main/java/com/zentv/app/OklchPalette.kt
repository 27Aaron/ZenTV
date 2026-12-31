package com.zentv.app

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import com.zentv.app.data.PlaybackSettings
import com.zentv.app.data.ThemeMode
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 零依赖 OKLCH 感知均匀色彩引擎（Björn Ottosson OKLab / OKLCH + CSS Color Level 4 色域二分映射）。
 *
 * 所有通道打包/拆包均用纯位运算完成，不依赖 `android.graphics.Color` 运行时桩方法，
 * 既可在纯 JVM 单元测试中精确验证色相、明度与 WCAG 对比度，也在 Android 绘制热路径上保持零分配。
 */
internal object Oklch {

    internal class Lch(val l: Float, val c: Float, val h: Float)

    private const val DEG_TO_RAD = PI / 180.0
    private const val RAD_TO_DEG = 180.0 / PI
    private const val GAMUT_EPS = 1e-6
    private const val GAMUT_BISECT_STEPS = 24
    private const val ZERO_CHROMA_EPS = 1e-5

    /**
     * 将感知均匀的 `oklch(l, c, h, alpha)` 转为 32 位 sRGB ARGB：
     * - [l] 感知明度（0 = 纯黑，1 = 纯白）；
     * - [c] 色度（0 = 无彩色，典型品牌色 0.15~0.25）；
     * - [h] 色相角（0~360°）；
     * - 超出 sRGB 色域时固定 [l] 与 [h]，二分收敛 [c] 至色域边界，杜绝生硬通道截断导致的色相漂移。
     */
    fun color(l: Float, c: Float, h: Float, alpha: Float = 1f): Int {
        val alphaByte = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        val cl = l.coerceIn(0f, 1f).toDouble()
        if (cl <= 0.0) return packArgb(alphaByte, 0, 0, 0)
        if (cl >= 1.0) return packArgb(alphaByte, 255, 255, 255)
        val cc = c.coerceAtLeast(0f).toDouble()
        val rad = h.toDouble() * DEG_TO_RAD
        val cosH = cos(rad)
        val sinH = sin(rad)
        var r = linearR(cl, cc, cosH, sinH)
        var g = linearG(cl, cc, cosH, sinH)
        var b = linearB(cl, cc, cosH, sinH)
        if (!inSrgbGamut(r, g, b)) {
            var lo = 0.0
            var hi = cc
            repeat(GAMUT_BISECT_STEPS) {
                val mid = (lo + hi) * 0.5
                val mr = linearR(cl, mid, cosH, sinH)
                val mg = linearG(cl, mid, cosH, sinH)
                val mb = linearB(cl, mid, cosH, sinH)
                if (inSrgbGamut(mr, mg, mb)) {
                    lo = mid
                } else {
                    hi = mid
                }
            }
            r = linearR(cl, lo, cosH, sinH)
            g = linearG(cl, lo, cosH, sinH)
            b = linearB(cl, lo, cosH, sinH)
        }
        return packArgb(
            alphaByte,
            linearToSrgbByte(r),
            linearToSrgbByte(g),
            linearToSrgbByte(b),
        )
    }

    /** 逆向将 sRGB ARGB 转换为 OKLCH，供单元测试核验色相一致、明度单调与往返精度。 */
    fun fromArgb(argb: Int): Lch {
        val r = srgbByteToLinear((argb ushr 16) and 0xFF)
        val g = srgbByteToLinear((argb ushr 8) and 0xFF)
        val b = srgbByteToLinear(argb and 0xFF)
        val lmsL = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val lmsM = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val lmsS = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        val l = 0.2104542553 * lmsL + 0.7936177850 * lmsM - 0.0040720468 * lmsS
        val a = 1.9779984951 * lmsL - 2.4285922050 * lmsM + 0.4505937099 * lmsS
        val bLab = 0.0259040371 * lmsL + 0.7827717662 * lmsM - 0.8086757660 * lmsS
        val c = hypot(a, bLab)
        val h = if (c < ZERO_CHROMA_EPS) {
            0.0
        } else {
            val deg = atan2(bLab, a) * RAD_TO_DEG
            if (deg < 0.0) deg + 360.0 else deg
        }
        return Lch(l.toFloat(), c.toFloat(), h.toFloat())
    }

    /** 替换 ARGB 的 Alpha 通道（[alpha] 0..1），RGB 原样保留。 */
    fun withAlpha(rgb: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        return (a shl 24) or (rgb and 0x00FFFFFF)
    }

    /** 按比例缩放已有颜色的 Alpha 通道（[factor] 0..1）。 */
    fun scaleAlpha(color: Int, factor: Float): Int {
        val baseA = (color ushr 24) and 0xFF
        val nextA = (baseA * factor.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
        return (nextA shl 24) or (color and 0x00FFFFFF)
    }

    /** 零分配四通道线性插值，用于停靠舞台与浮层逐帧过渡。 */
    fun lerp(from: Int, to: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        if (f <= 0f) return from
        if (f >= 1f) return to
        val a0 = (from ushr 24) and 0xFF
        val r0 = (from ushr 16) and 0xFF
        val g0 = (from ushr 8) and 0xFF
        val b0 = from and 0xFF
        val a1 = (to ushr 24) and 0xFF
        val r1 = (to ushr 16) and 0xFF
        val g1 = (to ushr 8) and 0xFF
        val b1 = to and 0xFF
        return packArgb(
            (a0 + (a1 - a0) * f).roundToInt(),
            (r0 + (r1 - r0) * f).roundToInt(),
            (g0 + (g1 - g0) * f).roundToInt(),
            (b0 + (b1 - b0) * f).roundToInt(),
        )
    }

    /** WCAG 2.1 相对亮度（0..1）。 */
    fun relativeLuminance(rgb: Int): Double {
        val r = srgbByteToLinear((rgb ushr 16) and 0xFF)
        val g = srgbByteToLinear((rgb ushr 8) and 0xFF)
        val b = srgbByteToLinear(rgb and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /** WCAG 2.1 对比度（1..21）。 */
    fun contrastRatio(fg: Int, bg: Int): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        val hi = maxOf(l1, l2)
        val lo = minOf(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun packArgb(a: Int, r: Int, g: Int, b: Int): Int =
        ((a.coerceIn(0, 255)) shl 24) or
            ((r.coerceIn(0, 255)) shl 16) or
            ((g.coerceIn(0, 255)) shl 8) or
            b.coerceIn(0, 255)

    private fun lmsL(l: Double, a: Double, b: Double): Double {
        val x = l + 0.3963377774 * a + 0.2158037573 * b
        return x * x * x
    }

    private fun lmsM(l: Double, a: Double, b: Double): Double {
        val x = l - 0.1055613458 * a - 0.0638541728 * b
        return x * x * x
    }

    private fun lmsS(l: Double, a: Double, b: Double): Double {
        val x = l - 0.0894841775 * a - 1.2914855480 * b
        return x * x * x
    }

    private fun linearR(l: Double, c: Double, cosH: Double, sinH: Double): Double {
        val a = c * cosH
        val b = c * sinH
        return +4.0767416621 * lmsL(l, a, b) - 3.3077115913 * lmsM(l, a, b) + 0.2309699292 * lmsS(l, a, b)
    }

    private fun linearG(l: Double, c: Double, cosH: Double, sinH: Double): Double {
        val a = c * cosH
        val b = c * sinH
        return -1.2684380046 * lmsL(l, a, b) + 2.6097574011 * lmsM(l, a, b) - 0.3413193965 * lmsS(l, a, b)
    }

    private fun linearB(l: Double, c: Double, cosH: Double, sinH: Double): Double {
        val a = c * cosH
        val b = c * sinH
        return -0.0041960863 * lmsL(l, a, b) - 0.7034186147 * lmsM(l, a, b) + 1.7076147010 * lmsS(l, a, b)
    }

    private fun inSrgbGamut(r: Double, g: Double, b: Double): Boolean =
        r >= -GAMUT_EPS && r <= 1.0 + GAMUT_EPS &&
            g >= -GAMUT_EPS && g <= 1.0 + GAMUT_EPS &&
            b >= -GAMUT_EPS && b <= 1.0 + GAMUT_EPS

    private fun linearToSrgbByte(linear: Double): Int {
        val clamped = linear.coerceIn(0.0, 1.0)
        val encoded = if (clamped <= 0.0031308) {
            12.92 * clamped
        } else {
            1.055 * clamped.pow(1.0 / 2.4) - 0.055
        }
        return (encoded * 255.0).roundToInt().coerceIn(0, 255)
    }

    private fun srgbByteToLinear(channel: Int): Double {
        val v = channel / 255.0
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }
}

/**
 * 全应用 OKLCH 语义调色板（非 data class，避免 `-keep class com.zentv.app.**` 保留无用合成方法）。
 *
 * 所有颜色在单例构造时由 [Oklch.color] 一次性算出 `Int` 常量，绘制与滚动期零计算开销：
 * - 深色主题（[DARK]）：微冷曜石暗场（`H = 264°`）+ 明亮央视朱红（`H = 25.5°, L = 0.670`）；
 * - 浅色主题（[LIGHT]）：柔润暖灰白抽屉（`H = 80°, L = 0.950`）+ 暖石停靠舞台（`L = 0.914`）+
 *   纯白微浮雕焦点卡与同相角沉稳朱红（`H = 25.5°, L = 0.500`），保证深浅双端品牌色零偏色且全达高对比可读标准。
 */
internal class ThemePalette(
    val isLight: Boolean,
    val brand: Int,
    val brandSub: Int,
    val onDarkMediaBrand: Int,
    val brandGhostDocked: Int,
    val brandGhostFullscreen: Int,
    val fullscreenBg: Int,
    val stageBg: Int,
    val drawerBg: Int,
    val drawerDividerRgb: Int,
    val drawerDividerBaseAlpha: Int,
    val drawerDividerPeakAlpha: Int,
    val thumbPlaceholder: Int,
    val thumbBorder: Int,
    val shrunkCoverBg: Int,
    val coverSubtitle: Int,
    val previewBorder: Int,
    val textFocused: Int,
    val textPrimary: Int,
    val textOption: Int,
    val textSecondary: Int,
    val textMuted: Int,
    val textSection: Int,
    val textDisabled: Int,
    val pressFill: Int,
    val tvFocusTop: Int,
    val tvFocusBottom: Int,
    val tvFocusStrokeTop: Int,
    val tvFocusStrokeBottom: Int,
    val phonePlayingTop: Int,
    val phonePlayingBottom: Int,
    val phonePlayingStrokeTop: Int,
    val phonePlayingStrokeBottom: Int,
    val starOutline: Int,
    val dayArrowEnabled: Int,
    val dayArrowDisabled: Int,
    val hudPillTop: Int,
    val hudPillBottom: Int,
    val hudPillStroke: Int,
    val hudText: Int,
    val hudMutedText: Int,
    val hudTrack: Int,
    val hudTextShadow: Int,
    val badgeFullFill: Int,
    val badgeFullStroke: Int,
    val badgeFullText: Int,
    val badgeDockedFill: Int,
    val badgeDockedStroke: Int,
    val badgeDockedText: Int,
    val trackDocked: Int,
    val trackFull: Int,
) {
    companion object {
        private const val BRAND_HUE = 25.5f
        private const val COOL_NEUTRAL_HUE = 264f
        private const val WARM_PAPER_HUE = 80f

        private val ON_DARK_MEDIA_BRAND = Oklch.color(0.670f, 0.208f, BRAND_HUE)
        private val BRAND_GHOST_FULLSCREEN = Oklch.withAlpha(ON_DARK_MEDIA_BRAND, 0.35f)
        private val TINT_LIGHT = Oklch.color(0.970f, 0.003f, COOL_NEUTRAL_HUE)
        private val SHRUNK_COVER_BG = Oklch.color(0.205f, 0.006f, COOL_NEUTRAL_HUE)
        private val COVER_SUBTITLE = Oklch.color(0.775f, 0.005f, COOL_NEUTRAL_HUE)
        private const val BLACK = 0xFF000000.toInt()
        private const val TRANSPARENT = 0x00000000
        private const val TRACK_FULL = 0x4DFFFFFF

        val DARK: ThemePalette = run {
            val brand = ON_DARK_MEDIA_BRAND
            val textFocused = Oklch.color(0.990f, 0.002f, COOL_NEUTRAL_HUE)
            val tvFocusTop = Oklch.withAlpha(TINT_LIGHT, 0.145f)
            val tvFocusBottom = Oklch.withAlpha(TINT_LIGHT, 0.055f)
            val tvFocusStrokeTop = Oklch.withAlpha(TINT_LIGHT, 0.28f)
            val tvFocusStrokeBottom = Oklch.withAlpha(TINT_LIGHT, 0.07f)
            val badgeStroke = Oklch.withAlpha(TINT_LIGHT, 0.15f)
            val badgeText = Oklch.color(0.925f, 0.003f, COOL_NEUTRAL_HUE)
            ThemePalette(
                isLight = false,
                brand = brand,
                brandSub = Oklch.color(0.630f, 0.155f, BRAND_HUE),
                onDarkMediaBrand = ON_DARK_MEDIA_BRAND,
                brandGhostDocked = Oklch.withAlpha(brand, 0.35f),
                brandGhostFullscreen = BRAND_GHOST_FULLSCREEN,
                fullscreenBg = BLACK,
                stageBg = Oklch.color(0.118f, 0.005f, COOL_NEUTRAL_HUE),
                drawerBg = Oklch.color(0.178f, 0.006f, COOL_NEUTRAL_HUE),
                drawerDividerRgb = Oklch.color(0.960f, 0.003f, COOL_NEUTRAL_HUE),
                drawerDividerBaseAlpha = 0x24,
                drawerDividerPeakAlpha = 0x78,
                thumbPlaceholder = Oklch.color(0.235f, 0.007f, COOL_NEUTRAL_HUE),
                thumbBorder = Oklch.withAlpha(Oklch.color(0.960f, 0.003f, COOL_NEUTRAL_HUE), 0.10f),
                shrunkCoverBg = SHRUNK_COVER_BG,
                coverSubtitle = COVER_SUBTITLE,
                previewBorder = Oklch.withAlpha(Oklch.color(0.960f, 0.003f, COOL_NEUTRAL_HUE), 0.15f),
                textFocused = textFocused,
                textPrimary = Oklch.color(0.955f, 0.003f, COOL_NEUTRAL_HUE),
                textOption = Oklch.color(0.915f, 0.004f, COOL_NEUTRAL_HUE),
                textSecondary = Oklch.color(0.815f, 0.005f, COOL_NEUTRAL_HUE),
                textMuted = Oklch.color(0.695f, 0.006f, COOL_NEUTRAL_HUE),
                textSection = Oklch.color(0.625f, 0.006f, COOL_NEUTRAL_HUE),
                textDisabled = Oklch.color(0.495f, 0.005f, COOL_NEUTRAL_HUE),
                pressFill = Oklch.withAlpha(Oklch.color(0.980f, 0.002f, COOL_NEUTRAL_HUE), 0.08f),
                tvFocusTop = tvFocusTop,
                tvFocusBottom = tvFocusBottom,
                tvFocusStrokeTop = tvFocusStrokeTop,
                tvFocusStrokeBottom = tvFocusStrokeBottom,
                phonePlayingTop = Oklch.scaleAlpha(tvFocusTop, 0.78f),
                phonePlayingBottom = Oklch.scaleAlpha(tvFocusBottom, 0.78f),
                phonePlayingStrokeTop = Oklch.scaleAlpha(tvFocusStrokeTop, 0.80f),
                phonePlayingStrokeBottom = Oklch.scaleAlpha(tvFocusStrokeBottom, 0.80f),
                starOutline = Oklch.color(0.600f, 0.006f, COOL_NEUTRAL_HUE),
                dayArrowEnabled = Oklch.withAlpha(textFocused, 0.80f),
                dayArrowDisabled = Oklch.withAlpha(textFocused, 0.22f),
                hudPillTop = Oklch.color(0.285f, 0.008f, COOL_NEUTRAL_HUE, alpha = 0.82f),
                hudPillBottom = Oklch.color(0.225f, 0.007f, COOL_NEUTRAL_HUE, alpha = 0.88f),
                hudPillStroke = Oklch.withAlpha(TINT_LIGHT, 0.19f),
                hudText = Oklch.color(0.975f, 0.002f, COOL_NEUTRAL_HUE),
                hudMutedText = Oklch.color(0.750f, 0.005f, COOL_NEUTRAL_HUE),
                hudTrack = Oklch.withAlpha(TINT_LIGHT, 0.18f),
                hudTextShadow = 0x59000000,
                badgeFullFill = Oklch.color(0.175f, 0.006f, COOL_NEUTRAL_HUE, alpha = 0.76f),
                badgeFullStroke = badgeStroke,
                badgeFullText = badgeText,
                badgeDockedFill = Oklch.color(0.245f, 0.007f, COOL_NEUTRAL_HUE),
                badgeDockedStroke = badgeStroke,
                badgeDockedText = badgeText,
                trackDocked = Oklch.color(0.285f, 0.007f, COOL_NEUTRAL_HUE),
                trackFull = TRACK_FULL,
            )
        }

        val LIGHT: ThemePalette = run {
            val brand = Oklch.color(0.500f, 0.200f, BRAND_HUE)
            val textFocused = Oklch.color(0.125f, 0.006f, COOL_NEUTRAL_HUE)
            val tintInk = Oklch.color(0.180f, 0.007f, COOL_NEUTRAL_HUE)
            ThemePalette(
                isLight = true,
                brand = brand,
                brandSub = Oklch.color(0.510f, 0.160f, BRAND_HUE),
                onDarkMediaBrand = ON_DARK_MEDIA_BRAND,
                brandGhostDocked = Oklch.withAlpha(brand, 0.36f),
                brandGhostFullscreen = BRAND_GHOST_FULLSCREEN,
                fullscreenBg = BLACK,
                stageBg = Oklch.color(0.914f, 0.007f, WARM_PAPER_HUE),
                drawerBg = Oklch.color(0.950f, 0.005f, WARM_PAPER_HUE),
                drawerDividerRgb = tintInk,
                drawerDividerBaseAlpha = 0x38,
                drawerDividerPeakAlpha = 0x80,
                thumbPlaceholder = Oklch.color(0.870f, 0.007f, WARM_PAPER_HUE),
                thumbBorder = Oklch.withAlpha(tintInk, 0.18f),
                shrunkCoverBg = SHRUNK_COVER_BG,
                coverSubtitle = COVER_SUBTITLE,
                previewBorder = Oklch.withAlpha(tintInk, 0.22f),
                textFocused = textFocused,
                textPrimary = Oklch.color(0.170f, 0.007f, COOL_NEUTRAL_HUE),
                textOption = Oklch.color(0.225f, 0.007f, COOL_NEUTRAL_HUE),
                textSecondary = Oklch.color(0.320f, 0.008f, COOL_NEUTRAL_HUE),
                textMuted = Oklch.color(0.400f, 0.008f, COOL_NEUTRAL_HUE),
                textSection = Oklch.color(0.445f, 0.008f, COOL_NEUTRAL_HUE),
                textDisabled = Oklch.color(0.595f, 0.006f, COOL_NEUTRAL_HUE),
                pressFill = Oklch.withAlpha(tintInk, 0.10f),
                tvFocusTop = Oklch.color(1.0f, 0f, 0f),
                tvFocusBottom = Oklch.color(0.986f, 0.003f, WARM_PAPER_HUE),
                tvFocusStrokeTop = Oklch.withAlpha(tintInk, 0.18f),
                tvFocusStrokeBottom = Oklch.withAlpha(tintInk, 0.30f),
                phonePlayingTop = Oklch.color(1.0f, 0f, 0f),
                phonePlayingBottom = Oklch.color(0.988f, 0.003f, WARM_PAPER_HUE),
                phonePlayingStrokeTop = Oklch.withAlpha(tintInk, 0.16f),
                phonePlayingStrokeBottom = Oklch.withAlpha(tintInk, 0.28f),
                starOutline = Oklch.color(0.460f, 0.008f, COOL_NEUTRAL_HUE),
                dayArrowEnabled = Oklch.withAlpha(textFocused, 0.85f),
                dayArrowDisabled = Oklch.withAlpha(textFocused, 0.28f),
                hudPillTop = Oklch.color(0.990f, 0.003f, WARM_PAPER_HUE, alpha = 0.94f),
                hudPillBottom = Oklch.color(0.945f, 0.006f, WARM_PAPER_HUE, alpha = 0.96f),
                hudPillStroke = Oklch.withAlpha(tintInk, 0.22f),
                hudText = Oklch.color(0.175f, 0.007f, COOL_NEUTRAL_HUE),
                hudMutedText = Oklch.color(0.405f, 0.008f, COOL_NEUTRAL_HUE),
                hudTrack = Oklch.withAlpha(tintInk, 0.22f),
                hudTextShadow = TRANSPARENT,
                badgeFullFill = Oklch.color(0.975f, 0.003f, WARM_PAPER_HUE, alpha = 0.66f),
                badgeFullStroke = Oklch.withAlpha(TINT_LIGHT, 0.30f),
                badgeFullText = Oklch.color(0.240f, 0.007f, COOL_NEUTRAL_HUE),
                badgeDockedFill = Oklch.color(0.962f, 0.004f, WARM_PAPER_HUE),
                badgeDockedStroke = Oklch.withAlpha(tintInk, 0.11f),
                badgeDockedText = Oklch.color(0.320f, 0.008f, COOL_NEUTRAL_HUE),
                trackDocked = Oklch.color(0.750f, 0.008f, WARM_PAPER_HUE),
                trackFull = TRACK_FULL,
            )
        }
    }
}

/** 当前进程生效的 OKLCH 调色板管理：支持深色 / 浅色手动切换与「自动」跟随系统深浅主题。 */
internal object OklchTheme {

    @Volatile
    var palette: ThemePalette = ThemePalette.DARK
        private set

    /**
     * 解析当前是否应展示浅色主题：
     * - [ThemeMode.DARK] / [ThemeMode.LIGHT] 直接生效；
     * - [ThemeMode.AUTO]：仅在支持系统深色模式的非电视设备（Android 10 / API 29+）上跟随系统
     *   `UI_MODE_NIGHT_NO` 切浅色；电视端及 Android 9 及以下不支持系统切换的老设备统一兜底深色。
     */
    internal fun resolveIsLight(
        mode: ThemeMode,
        isTv: Boolean,
        sdkInt: Int,
        uiModeNightMask: Int,
    ): Boolean = when (mode) {
        ThemeMode.DARK -> false
        ThemeMode.LIGHT -> true
        ThemeMode.AUTO -> !isTv &&
            sdkInt >= Build.VERSION_CODES.Q &&
            uiModeNightMask == Configuration.UI_MODE_NIGHT_NO
    }

    fun resolve(context: Context, mode: ThemeMode): ThemePalette {
        val nightMask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val isLight = resolveIsLight(mode, context.isTv(), Build.VERSION.SDK_INT, nightMask)
        return if (isLight) ThemePalette.LIGHT else ThemePalette.DARK
    }

    /** 同步当前生效调色板；实际配色发生变化时返回 true，未变则返回 false。 */
    fun sync(context: Context, mode: ThemeMode = PlaybackSettings.themeMode(context)): Boolean {
        val next = resolve(context, mode)
        if (next === palette) return false
        palette = next
        return true
    }
}
