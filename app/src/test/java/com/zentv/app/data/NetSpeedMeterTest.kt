package com.zentv.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class NetSpeedMeterTest {

    @Test
    fun computeRateHandlesNormalZeroNegativeAndLargeDeltas() {
        assertEquals(0L, NetSpeedMeter.computeRateBytesPerSec(0L, 1_000L))
        assertEquals(0L, NetSpeedMeter.computeRateBytesPerSec(-512L, 1_000L))
        assertEquals(0L, NetSpeedMeter.computeRateBytesPerSec(1_024L, 0L))
        assertEquals(0L, NetSpeedMeter.computeRateBytesPerSec(1_024L, -100L))
        assertEquals(2_048L, NetSpeedMeter.computeRateBytesPerSec(1_024L, 500L))
        assertEquals(1_048_576L, NetSpeedMeter.computeRateBytesPerSec(1_048_576L, 1_000L))
        // 超大增量不溢出
        assertEquals(
            5_000_000_000_000_000_000L,
            NetSpeedMeter.computeRateBytesPerSec(5_000_000_000_000_000_000L, 1_000L),
        )
    }

    @Test
    fun formatRateSwitchesCleanlyFromKbToMb() {
        assertEquals("0 KB/s", NetSpeedMeter.formatRate(-10L))
        assertEquals("0 KB/s", NetSpeedMeter.formatRate(0L))
        assertEquals("0 KB/s", NetSpeedMeter.formatRate(511L))
        assertEquals("1 KB/s", NetSpeedMeter.formatRate(512L))
        assertEquals("12 KB/s", NetSpeedMeter.formatRate(12 * 1024L))
        assertEquals("999 KB/s", NetSpeedMeter.formatRate(999 * 1024L))
        assertEquals("1.0 MB/s", NetSpeedMeter.formatRate(1000 * 1024L))
        assertEquals("1.0 MB/s", NetSpeedMeter.formatRate(1024 * 1024L))
        assertEquals("2.5 MB/s", NetSpeedMeter.formatRate(2_621_440L))
        assertEquals("12.4 MB/s", NetSpeedMeter.formatRate(13_002_342L))
    }

    @Test
    fun formatDisplayShowsDownlinkAndUplinkSeparately() {
        assertEquals(
            "↓ 0 KB/s  ↑ 0 KB/s",
            NetSpeedMeter.formatDisplay(0L, 0L),
        )
        assertEquals(
            "↓ 1.5 MB/s  ↑ 3 KB/s",
            NetSpeedMeter.formatDisplay(1_572_864L, 3 * 1024L),
        )
    }

    @Test
    fun slidingWindowSmoothsHlsBurstAndDropsToZeroWhenIdle() {
        val meter = NetSpeedMeter(uid = 0)
        val mb = 1024L * 1024L
        val kb = 1024L

        // 首帧建基线：500ms 后快速出首批结果
        meter.recordRates(0L, 0L, 1_000L)
        assertEquals("↓ 0 KB/s  ↑ 0 KB/s", NetSpeedMeter.formatDisplay(meter.rxBytesPerSec, meter.txBytesPerSec))
        assertEquals(500L, meter.nextDelayMs())

        // 500ms 内拉完一个 2MB HLS 分片、上行 12KB ACK → 立刻响应
        meter.recordRates(2 * mb, 12 * kb, 1_500L)
        assertEquals("↓ 4.0 MB/s  ↑ 24 KB/s", NetSpeedMeter.formatDisplay(meter.rxBytesPerSec, meter.txBytesPerSec))
        assertEquals(1_000L, meter.nextDelayMs())

        // 分片间隙连续 3 秒无新字节：仍在 4 秒窗口内，保持真实平均码率而不是跳 0
        meter.recordRates(2 * mb, 12 * kb, 2_500L)
        assertEquals("↓ 1.3 MB/s  ↑ 8 KB/s", NetSpeedMeter.formatDisplay(meter.rxBytesPerSec, meter.txBytesPerSec))
        meter.recordRates(2 * mb, 12 * kb, 3_500L)
        assertEquals("↓ 819 KB/s  ↑ 5 KB/s", NetSpeedMeter.formatDisplay(meter.rxBytesPerSec, meter.txBytesPerSec))
        meter.recordRates(2 * mb, 12 * kb, 4_500L)
        assertEquals("↓ 585 KB/s  ↑ 3 KB/s", NetSpeedMeter.formatDisplay(meter.rxBytesPerSec, meter.txBytesPerSec))

        // 真正停播超过 4 秒后，旧突发滑出窗口，自然归零
        meter.recordRates(2 * mb, 12 * kb, 5_500L)
        assertEquals("↓ 0 KB/s  ↑ 0 KB/s", NetSpeedMeter.formatDisplay(meter.rxBytesPerSec, meter.txBytesPerSec))

        // 退后台 reset 清空状态
        meter.reset()
        assertEquals(500L, meter.nextDelayMs())
        meter.recordRates(2 * mb, 12 * kb, 20_000L)
        assertEquals("↓ 0 KB/s  ↑ 0 KB/s", NetSpeedMeter.formatDisplay(meter.rxBytesPerSec, meter.txBytesPerSec))
    }
}
