package com.zentv.app

import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.SpannedString
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import kotlin.math.roundToInt

/**
 * 中英文混排排版工具：
 *
 * 1. 盘古空格：在中文汉字与英文/数字之间自动插入半角空格（不拆开 CCTV5+、1080P 等整体），
 *    读起来更透气；
 * 2. 光学对齐：保持拉丁字母/数字原生 1.00× 字号不放大，仅对拉丁/数字片段做轻微基线上提并补齐
 *    CJK 行基线度量，让纯英文、中英混排与纯中文在同位切换时字号与纵轴严格一致。
 */
internal object Typography {

    private const val LATIN_BASELINE_LIFT_RATIO = 0.015f
    private const val FORMAT_CACHE_SIZE = 256

    /** 53 个频道名 + 活跃节目名高频复用，LRU 缓存省掉滚动与定时刷新时的重复扫描与 Span 分配 */
    private val formatCache = object : LinkedHashMap<String, CharSequence>(FORMAT_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CharSequence>?): Boolean =
            size > FORMAT_CACHE_SIZE
    }

    /**
     * 格式化中英混排展示文案：先补齐中英/中数之间的空格，再对所有含拉丁/数字的文案保持原生 1.00× 字号
     * 并附加轻微基线上提；纯英文/数字文案（如 `CCTV1`、`CGTN`、`4K`）同步补齐 CJK 行基线度量，避免与
     * 中英混排/纯中文文案切换时基线上下跳动。纯中文文案零 Span 原样返回，并按原文做有界 LRU 缓存。
     */
    fun format(text: CharSequence): CharSequence {
        if (text is Spanned) return text
        val raw = text.toString()
        if (raw.isEmpty()) return raw
        synchronized(formatCache) { formatCache[raw] }?.let { return it }
        val spaced = spacing(raw)
        val formatted = if (!hasLatinOrDigit(spaced)) {
            spaced
        } else {
            applyLatinOpticalBalance(spaced, needsCjkLineMetrics = !hasCjk(spaced))
        }
        synchronized(formatCache) { formatCache[raw] = formatted }
        return formatted
    }

    /**
     * 在中文汉字与英文/数字之间补齐一个半角空格（不修改原始数据，仅用于展示）：
     * - `CGTN外语纪录频道` → `CGTN 外语纪录频道`
     * - `新闻30分` → `新闻 30 分`
     * - `CCTV5+体育` → `CCTV5+ 体育`
     * - `特别呈现(英)2026-293` → `特别呈现(英) 2026-293`
     * - `CCTV1` / `1080P` / 已有空格的文本保持原样。
     */
    internal fun spacing(raw: String): String {
        if (raw.length < 2) return raw
        var sb: StringBuilder? = null
        val n = raw.length
        for (i in 0 until n) {
            val ch = raw[i]
            if (i > 0 && needsSpaceBetween(raw[i - 1], ch, if (i >= 2) raw[i - 2] else '\u0000')) {
                if (sb == null) {
                    sb = StringBuilder(n + 4).append(raw, 0, i)
                }
                sb.append(' ')
            }
            sb?.append(ch)
        }
        return sb?.toString() ?: raw
    }

    private fun needsSpaceBetween(prev: Char, curr: Char, prevPrev: Char): Boolean {
        if (prev.isWhitespace() || curr.isWhitespace()) return false
        // 汉字后接英文/数字
        if (isCjk(prev) && isLatinOrDigit(curr)) return true
        // 英文/数字后接汉字
        if (isLatinOrDigit(prev) && isCjk(curr)) return true
        // 英文/数字尾缀（如 CCTV5+、100%）后接汉字
        if ((prev == '+' || prev == '%') && isLatinOrDigit(prevPrev) && isCjk(curr)) return true
        // 右半角括号后紧跟英文/数字（如 特别呈现(英)2026-293）
        if (prev == ')' && isLatinOrDigit(curr)) return true
        return false
    }

    internal fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF ||
            code in 0x3400..0x4DBF ||
            code in 0xF900..0xFAFF
    }

    internal fun isLatinOrDigit(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9'

    internal fun hasCjk(text: String): Boolean {
        for (ch in text) {
            if (isCjk(ch)) return true
        }
        return false
    }

    internal fun hasLatinOrDigit(text: String): Boolean {
        for (ch in text) {
            if (isLatinOrDigit(ch)) return true
        }
        return false
    }

    private fun applyLatinOpticalBalance(text: String, needsCjkLineMetrics: Boolean): CharSequence {
        val spannable = SpannableString(text)
        // 纯 JVM 单测下 android.jar 的 SpannableString 为空桩（length == 0），回退原文确保单测可用
        if (spannable.length != text.length) return text
        var i = 0
        val n = text.length
        while (i < n) {
            if (isLatinOrDigit(text[i])) {
                val start = i
                i++
                while (i < n && isLatinRunContinuation(text, i)) {
                    i++
                }
                spannable.setSpan(
                    LatinOpticalSpan(),
                    start,
                    i,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            } else {
                i++
            }
        }
        if (needsCjkLineMetrics) {
            spannable.setSpan(
                CjkLineMetricsSpan,
                0,
                text.length,
                Spanned.SPAN_INCLUSIVE_INCLUSIVE,
            )
        }
        return SpannedString(spannable)
    }

    internal fun isLatinRunContinuation(text: String, index: Int): Boolean {
        val ch = text[index]
        return isLatinOrDigit(ch) || ch == '+' || ch == '-' || ch == ':' || ch == '.' || ch == '%' || ch == '/'
    }

    private class LatinOpticalSpan : MetricAffectingSpan() {
        override fun updateDrawState(tp: TextPaint) = apply(tp)
        override fun updateMeasureState(tp: TextPaint) = apply(tp)

        private fun apply(tp: TextPaint) {
            if (tp.textSize > 0f) {
                tp.baselineShift -= (tp.textSize * LATIN_BASELINE_LIFT_RATIO).roundToInt().coerceAtLeast(1)
            }
        }
    }

    /**
     * 为纯英文/数字文案（如 `CGTN`、`CCTV1`、`4K`）补齐与含中文文案一致的 CJK 行高与基线度量，
     * 防止纯英文走 Roboto 非对称度量而中文走 Noto Sans CJK 回退度量，导致同位切换时字面上下跳动。
     */
    private object CjkLineMetricsSpan : LineHeightSpan.WithDensity {
        private const val CACHE_SLOTS = 16
        private val measurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        private val cacheKeys = LongArray(CACHE_SLOTS)
        private val cacheValues = LongArray(CACHE_SLOTS)
        private var cacheCount = 0
        private var nextEvict = 0

        override fun chooseHeight(
            text: CharSequence,
            start: Int,
            end: Int,
            spanstartv: Int,
            lineHeight: Int,
            fm: Paint.FontMetricsInt,
        ) {
            // StaticLayout 优先调用带 TextPaint 的 WithDensity 重载
        }

        override fun chooseHeight(
            text: CharSequence,
            start: Int,
            end: Int,
            spanstartv: Int,
            lineHeight: Int,
            fm: Paint.FontMetricsInt,
            paint: TextPaint?,
        ) {
            val tp = paint ?: return
            val baseSize = tp.textSize
            if (baseSize <= 0f) return
            val packed = resolveCjkAscentDescent(baseSize, tp.typeface)
            val cjkAscent = (packed shr 32).toInt()
            val cjkDescent = packed.toInt()
            if (cjkAscent < fm.ascent) fm.ascent = cjkAscent
            if (cjkAscent < fm.top) fm.top = cjkAscent
            if (cjkDescent > fm.descent) fm.descent = cjkDescent
            if (cjkDescent > fm.bottom) fm.bottom = cjkDescent
        }

        private fun resolveCjkAscentDescent(baseSize: Float, typeface: Typeface?): Long {
            val sizeBits = (baseSize * 100f).roundToInt().toLong() and 0xFFFFFFFFL
            val typeBits = typeface.hashCode().toLong() shl 32
            val key = typeBits or sizeBits
            synchronized(measurePaint) {
                for (i in 0 until cacheCount) {
                    if (cacheKeys[i] == key) return cacheValues[i]
                }
                measurePaint.textSize = baseSize
                measurePaint.typeface = typeface
                val layout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    StaticLayout.Builder.obtain("国", 0, 1, measurePaint, Int.MAX_VALUE / 2)
                        .setIncludePad(false)
                        .apply {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                setUseLineSpacingFromFallbacks(true)
                            }
                        }
                        .build()
                } else {
                    @Suppress("DEPRECATION")
                    StaticLayout(
                        "国",
                        measurePaint,
                        Int.MAX_VALUE / 2,
                        Layout.Alignment.ALIGN_NORMAL,
                        1f,
                        0f,
                        false,
                    )
                }
                val baseline = layout.getLineBaseline(0)
                val cjkAscent = -baseline
                val cjkDescent = layout.getLineBottom(0) - baseline
                val packed = (cjkAscent.toLong() shl 32) or (cjkDescent.toLong() and 0xFFFFFFFFL)
                val slot = if (cacheCount < CACHE_SLOTS) {
                    cacheCount++
                } else {
                    nextEvict.also { nextEvict = (nextEvict + 1) % CACHE_SLOTS }
                }
                cacheKeys[slot] = key
                cacheValues[slot] = packed
                return packed
            }
        }
    }
}
