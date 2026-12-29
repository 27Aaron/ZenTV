package com.zentv.app.update

/**
 * 发布版本号比较（SemVer 2.0.0）：按点分段、逐段比数字（缺的一段当 0）；
 * 主版本相同时，无预发布后缀（正式版）高于带 `-` 预发布后缀的版本，忽略 `+` 构建元数据。
 */
internal object SemVer {

    /** [candidate] 是不是比 [installed] 新（允许两边带 `v` 前缀） */
    fun isNewer(candidate: String, installed: String): Boolean =
        compare(candidate, installed) > 0

    fun compare(a: String, b: String): Int {
        val left = normalize(a)
        val right = normalize(b)
        val leftParts = corePartsOf(left)
        val rightParts = corePartsOf(right)
        val size = maxOf(leftParts.size, rightParts.size)
        var index = 0
        while (index < size) {
            val diff = leftParts.getOrElse(index) { 0 }.compareTo(rightParts.getOrElse(index) { 0 })
            if (diff != 0) return diff
            index++
        }
        return comparePrerelease(prereleaseOf(left), prereleaseOf(right))
    }

    private fun normalize(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')

    private fun corePartsOf(normalized: String): List<Int> =
        normalized.substringBefore('-')
            .split('.')
            .map { it.toIntOrNull() ?: 0 }

    private fun prereleaseOf(normalized: String): String? {
        val dash = normalized.indexOf('-')
        return if (dash >= 0) normalized.substring(dash + 1) else null
    }

    private fun comparePrerelease(a: String?, b: String?): Int {
        if (a == b) return 0
        if (a == null) return 1
        if (b == null) return -1
        val left = a.split('.')
        val right = b.split('.')
        val common = minOf(left.size, right.size)
        var index = 0
        while (index < common) {
            val l = left[index]
            val r = right[index]
            if (l != r) {
                val ln = l.toIntOrNull()
                val rn = r.toIntOrNull()
                return when {
                    ln != null && rn != null -> ln.compareTo(rn)
                    ln != null -> -1
                    rn != null -> 1
                    else -> l.compareTo(r)
                }
            }
            index++
        }
        return left.size.compareTo(right.size)
    }
}
