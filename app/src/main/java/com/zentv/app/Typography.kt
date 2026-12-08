package com.zentv.app

import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import kotlin.math.roundToInt

/**
 * 中英文混排排版工具：
 *
 * Android 上 Noto Sans CJK 汉字的视觉高度（约 0.86em）明显高于 Roboto 拉丁字母/数字（约 0.71em），
 * 混排时汉字容易看起来比英文高一截。对混排文本里的拉丁/数字片段做轻微字高与基线光学补偿，
 * 让中英文上下缘视觉对齐。
 */
internal object Typography {

    private const val LATIN_OPTICAL_SCALE = 1.06f
    private const val LATIN_BASELINE_LIFT_RATIO = 0.025f

    /**
     * 格式化中英混排展示文案：仅在同时包含汉字与拉丁/数字时附加光学对齐 Span，
     * 纯中文或纯英文直接原样返回，零多余分配。
     */
    fun format(text: CharSequence): CharSequence {
        val raw = text.toString()
        if (raw.isEmpty()) return raw
        if (!hasCjkAndLatin(raw)) return raw
        return applyLatinOpticalBalance(raw)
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
        return spannable
    }

    private fun isLatinRunChar(ch: Char): Boolean = isLatinOrDigit(ch)

    private fun isLatinRunContinuation(text: String, index: Int): Boolean {
        val ch = text[index]
        if (isLatinOrDigit(ch) || ch == '+' || ch == '-' || ch == ':' || ch == '.') return true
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
