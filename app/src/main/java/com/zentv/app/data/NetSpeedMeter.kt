package com.zentv.app.data

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock

/**
 * 统计本应用进程（按当前 UID）实时下行/上行网速：
 * - 使用系统原生 [TrafficStats.getUidRxBytes] / [TrafficStats.getUidTxBytes]，零额外权限；
 * - 只统计 ZenTV 自身流量，排除盒子/手机里其他后台应用的干扰，方便随时核验真实上下行；
 * - 采用 4 秒滑动窗口（每秒刷新）：HLS 直播分片通常每 3~4 秒突发拉取一次，
 *   滑动窗口既能如实反映当前码率与真实上行，又避免分片间隙频繁闪回 `0 KB/s`；
 * - 只在界面可见时由调用方按秒驱动，退后台或隐藏时自动停止，零常驻后台耗电。
 */
internal class NetSpeedMeter(
    private val uid: Int = Process.myUid(),
) {
    private val sampleTimes = LongArray(WINDOW_SLOTS)
    private val sampleRx = LongArray(WINDOW_SLOTS)
    private val sampleTx = LongArray(WINDOW_SLOTS)
    private var sampleCount: Int = 0
    private var headIndex: Int = 0
    private var hasFreshSample: Boolean = false

    var rxBytesPerSec: Long = 0L
        private set
    var txBytesPerSec: Long = 0L
        private set

    fun isSupported(): Boolean =
        TrafficStats.getUidRxBytes(uid) != UNSUPPORTED_BYTES &&
            TrafficStats.getUidTxBytes(uid) != UNSUPPORTED_BYTES

    /**
     * 采样一次当前网速并更新 [rxBytesPerSec] / [txBytesPerSec]；
     * 内核不支持 UID 统计时返回 false。
     */
    fun sampleRates(nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        if (rx == UNSUPPORTED_BYTES || tx == UNSUPPORTED_BYTES) return false
        recordRates(rx, tx, nowMs)
        return true
    }

    /** 记录一次原始 UID 累计字节快照并刷新滑动窗口速率（便于单测直接验证状态机） */
    internal fun recordRates(rx: Long, tx: Long, nowMs: Long) {
        val lastDeltaMs = if (sampleCount > 0) nowMs - sampleTimes[headIndex] else -1L
        if (sampleCount == 0 || lastDeltaMs <= 0L || lastDeltaMs > STALE_BASELINE_MS) {
            sampleTimes[0] = nowMs
            sampleRx[0] = rx
            sampleTx[0] = tx
            sampleCount = 1
            headIndex = 0
            hasFreshSample = false
            return
        }
        if (lastDeltaMs < MIN_INTERVAL_MS) return

        val next = (headIndex + 1) % WINDOW_SLOTS
        sampleTimes[next] = nowMs
        sampleRx[next] = rx
        sampleTx[next] = tx
        headIndex = next
        if (sampleCount < WINDOW_SLOTS) sampleCount++

        val anchor = findWindowAnchor(nowMs)
        val dtMs = nowMs - sampleTimes[anchor]
        rxBytesPerSec = computeRateBytesPerSec(rx - sampleRx[anchor], dtMs)
        txBytesPerSec = computeRateBytesPerSec(tx - sampleTx[anchor], dtMs)
        hasFreshSample = true
    }

    /** 在环形缓冲里挑出不超过窗口上限、时间跨度最长的锚点（至少保底取上一次采样点） */
    private fun findWindowAnchor(nowMs: Long): Int {
        var anchor = (headIndex - 1 + WINDOW_SLOTS) % WINDOW_SLOTS
        for (back in sampleCount - 1 downTo 1) {
            val idx = (headIndex - back + WINDOW_SLOTS) % WINDOW_SLOTS
            if (nowMs - sampleTimes[idx] <= WINDOW_MAX_MS) {
                anchor = idx
                break
            }
        }
        return anchor
    }

    /** 首次采样前先隔 500ms 尽快出真实数值，之后按 1 秒稳定节拍刷新 */
    fun nextDelayMs(): Long = if (hasFreshSample) SAMPLE_INTERVAL_MS else FIRST_SAMPLE_MS

    /** 页面退后台或停止采样时清基线，避免把休眠/停播期间的时长摊进平均网速 */
    fun reset() {
        sampleCount = 0
        headIndex = 0
        rxBytesPerSec = 0L
        txBytesPerSec = 0L
        hasFreshSample = false
    }

    companion object {
        private const val UNSUPPORTED_BYTES = TrafficStats.UNSUPPORTED.toLong()
        private const val WINDOW_SLOTS = 5
        private const val WINDOW_MAX_MS = 4_500L
        private const val MIN_INTERVAL_MS = 350L
        private const val STALE_BASELINE_MS = 6_000L
        private const val FIRST_SAMPLE_MS = 500L
        private const val SAMPLE_INTERVAL_MS = 1_000L
        private const val BYTES_PER_KB = 1024L
        private const val BYTES_PER_MB = 1024L * 1024L
        private const val KB_THRESHOLD_MB = 1000L

        /** 按字节增量与单调耗时换算每秒字节数；网卡重置导致负增量时归零保护 */
        internal fun computeRateBytesPerSec(deltaBytes: Long, elapsedMs: Long): Long {
            if (deltaBytes <= 0L || elapsedMs <= 0L) return 0L
            return if (deltaBytes > Long.MAX_VALUE / 1000L) {
                (deltaBytes / elapsedMs) * 1000L
            } else {
                (deltaBytes * 1000L) / elapsedMs
            }
        }

        /**
         * 纯整数拆分速率的数值部分（零 String.format 分配）：
         * - 0..999 KB/s 保留整数（最多 3 位数字，避免宽度跳动）；
         * - ≥ 1000 KB/s 自动进位为一位小数（如 `1.0`、`12.4`）。
         */
        internal fun formatValue(bytesPerSec: Long): String {
            if (bytesPerSec <= 0L) return "0"
            val kb = (bytesPerSec + BYTES_PER_KB / 2L) / BYTES_PER_KB
            if (kb < KB_THRESHOLD_MB) return kb.toString()
            val tenthsMb = ((bytesPerSec * 10L) + BYTES_PER_MB / 2L) / BYTES_PER_MB
            val whole = tenthsMb / 10L
            val frac = tenthsMb % 10L
            return "$whole.$frac"
        }

        /** 与 [formatValue] 配对的单位字符串（`KB/s` 或 `MB/s`） */
        internal fun formatUnit(bytesPerSec: Long): String {
            if (bytesPerSec <= 0L) return "KB/s"
            val kb = (bytesPerSec + BYTES_PER_KB / 2L) / BYTES_PER_KB
            return if (kb < KB_THRESHOLD_MB) "KB/s" else "MB/s"
        }

        internal fun formatRate(bytesPerSec: Long): String =
            "${formatValue(bytesPerSec)} ${formatUnit(bytesPerSec)}"

        internal fun formatDisplay(rxBytesPerSec: Long, txBytesPerSec: Long): String =
            "↓ ${formatRate(rxBytesPerSec)}  ↑ ${formatRate(txBytesPerSec)}"
    }
}
