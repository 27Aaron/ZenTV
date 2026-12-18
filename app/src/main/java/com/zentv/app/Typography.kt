package com.zentv.app

import android.text.SpannableString
import android.text.Spanned
import android.text.SpannedString
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import kotlin.math.roundToInt

/**
 * 中英文混排排版工具：
 *
 * 1. 盘古空格：在中文汉字与英文/数字之间自动插入半角空格（不拆开 CCTV5+、1080P 等整体），
 *    读起来更透气；
 * 2. 光学对齐：Android 上 Noto Sans CJK 汉字的视觉高度（约 0.86em）明显高于 Roboto 拉丁字母/数字
 *    （约 0.71em），混排时对拉丁/数字片段做轻微字高与基线补偿，让中英文上下缘视觉对齐。
 */
internal object Typography {

    private const val LATIN_OPTICAL_SCALE = 1.06f
    private const val LATIN_BASELINE_LIFT_RATIO = 0.025f
    private const val FORMAT_CACHE_SIZE = 256

    /** 53 个频道名 + 活跃节目名高频复用，LRU 缓存省掉滚动与定时刷新时的重复扫描与 Span 分配 */
    private val formatCache = object : LinkedHashMap<String, CharSequence>(FORMAT_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CharSequence>?): Boolean =
            size > FORMAT_CACHE_SIZE
    }

    /**
     * 格式化中英混排展示文案：先补齐中英/中数之间的空格，再对混排文本附加光学对齐 Span。
     * 纯中文或纯英文直接原样返回，并按原文做有界 LRU 缓存。
     */
    fun format(text: CharSequence): CharSequence {
        val raw = text.toString()
        if (raw.isEmpty()) return raw
        synchronized(formatCache) { formatCache[raw] }?.let { return it }
        val spaced = spacing(raw)
        val formatted = if (!hasCjkAndLatin(spaced)) spaced else applyLatinOpticalBalance(spaced)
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

    private fun hasCjkAndLatin(text: String): Boolean {
        var hasCjk = false
        var hasLatin = false
        for (ch in text) {
            if (isCjk(ch)) hasCjk = true
            else if (isLatinOrDigit(ch)) hasLatin = true
            if (hasCjk && hasLatin) return true
        }
        return false
    }

    private fun applyLatinOpticalBalance(text: String): CharSequence {
        val spannable = SpannableString(text)
        var i = 0
        val n = text.length
        while (i < n) {
            if (isLatinRunChar(text[i])) {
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
        return SpannedString(spannable)
    }

    private fun isLatinRunChar(ch: Char): Boolean = isLatinOrDigit(ch)

    private fun isLatinRunContinuation(text: String, index: Int): Boolean {
        val ch = text[index]
        if (isLatinOrDigit(ch) || ch == '+' || ch == '-' || ch == ':' || ch == '.' || ch == '%') return true
        return false
    }

    private class LatinOpticalSpan : MetricAffectingSpan() {
        override fun updateDrawState(tp: TextPaint) = apply(tp)
        override fun updateMeasureState(tp: TextPaint) = apply(tp)

        private fun apply(tp: TextPaint) {
            tp.textSize *= LATIN_OPTICAL_SCALE
            tp.baselineShift -= (tp.textSize * LATIN_BASELINE_LIFT_RATIO).roundToInt()
        }
    }
}
