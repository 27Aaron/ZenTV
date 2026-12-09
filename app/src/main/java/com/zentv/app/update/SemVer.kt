package com.zentv.app.update

/**
 * 发布版本号比较（SemVer 里够用的那部分）：按点分段、逐段比数字，缺的一段当 0。
 *
 * 预发布后缀（`1.2.3-beta.1`）只比主版本：GitHub 的 `latest` 接口本来就不返回预发布版本，
 * 这里收下也只是为了不把 `0.6.4-beta` 误当成 `0.6.4` 之后的正式版。
 */
internal object SemVer {

    /** [candidate] 是不是比 [installed] 新（允许两边带 `v` 前缀） */
    fun isNewer(candidate: String, installed: String): Boolean =
        compare(candidate, installed) > 0

    fun compare(a: String, b: String): Int {
        val left = partsOf(a)
        val right = partsOf(b)
        val size = maxOf(left.size, right.size)
        var index = 0
        while (index < size) {
            val diff = left.getOrElse(index) { 0 }.compareTo(right.getOrElse(index) { 0 })
            if (diff != 0) return diff
            index++
        }
        return 0
    }

    private fun partsOf(raw: String): List<Int> =
        trimPrefix(raw)
            .substringBefore('-')
            .substringBefore('+')
            .split('.')
            .map { it.toIntOrNull() ?: 0 }

    private fun trimPrefix(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("v") || trimmed.startsWith("V")) trimmed.substring(1) else trimmed
    }
}
