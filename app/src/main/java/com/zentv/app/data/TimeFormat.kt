package com.zentv.app.data

private const val SEC_PER_DAY = 24 * 3600L

/** 饱和加法：避免 `startAt + durationSec` 接近 [Long.MAX_VALUE] 时回绕成负数 */
internal fun safeAdd(a: Long, b: Long): Long =
    if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

/**
 * 本地时区的「时:分」或「时:分:秒」，兼容 API 21 的欧几里得取模（负时间戳、负时区偏移也不出负数）。
 */
internal fun formatClock(
    epochSec: Long,
    tzOffsetMs: Int,
    includeSeconds: Boolean = false,
): String {
    val totalSec = epochSec + tzOffsetMs / 1000L
    val secOfDay = totalSec.mod(SEC_PER_DAY).toInt()
    val hour = secOfDay / 3600
    val minute = (secOfDay % 3600) / 60
    val second = secOfDay % 60
    return buildString(if (includeSeconds) 8 else 5) {
        appendTwoDigits(hour)
        append(':')
        appendTwoDigits(minute)
        if (includeSeconds) {
            append(':')
            appendTwoDigits(second)
        }
    }
}

/** 起止时间段，如 `20:30 - 22:00`。 */
internal fun formatTimeRange(startAt: Long, durationSec: Long, tzOffsetMs: Int): String {
    val start = formatClock(startAt, tzOffsetMs)
    val endAt = safeAdd(startAt, durationSec.coerceAtLeast(0L))
    val end = formatClock(endAt, tzOffsetMs)
    return "$start - $end"
}

private fun StringBuilder.appendTwoDigits(value: Int) {
    if (value < 10) append('0')
    append(value)
}
