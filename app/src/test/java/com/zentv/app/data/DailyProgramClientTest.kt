package com.zentv.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** 单日全天节目单 Protobuf 解码与北京时间跨日日期计算的单元测试。 */
class DailyProgramClientTest {

    @Test
    fun targetDateYmdRollsOverAtEveningAndHandlesCalendarBoundaries() {
        // 2026-12-06 23:16 +08:00 -> 次日 20261207
        assertEquals("20261207", DailyProgramClient.targetDateYmd(beijingEpoch(2026, 12, 6, 23, 16)))
        // 2026-12-07 00:02 +08:00 -> 当日 20261207
        assertEquals("20261207", DailyProgramClient.targetDateYmd(beijingEpoch(2026, 12, 7, 0, 2)))
        // 跨年：2026-12-31 23:30 +08:00 -> 20270101
        assertEquals("20270101", DailyProgramClient.targetDateYmd(beijingEpoch(2026, 12, 31, 23, 30)))
        // 闰年：2028-02-28 22:00 +08:00 -> 20280229
        assertEquals("20280229", DailyProgramClient.targetDateYmd(beijingEpoch(2028, 2, 28, 22, 0)))
        // 平年：2026-02-28 22:00 +08:00 -> 20260301
        assertEquals("20260301", DailyProgramClient.targetDateYmd(beijingEpoch(2026, 2, 28, 22, 0)))
    }

    @Test
    fun dateYmdAlwaysReturnsTheLocalBeijingDay() {
        // 深夜仍是当天，rollover 只发生在 targetDateYmd 的 18 点分支
        assertEquals("20261206", DailyProgramClient.dateYmd(beijingEpoch(2026, 12, 6, 23, 16)))
        assertEquals("20261207", DailyProgramClient.dateYmd(beijingEpoch(2026, 12, 7, 0, 2)))
        assertEquals("20261231", DailyProgramClient.dateYmd(beijingEpoch(2026, 12, 31, 23, 30)))
        assertEquals("20280228", DailyProgramClient.dateYmd(beijingEpoch(2028, 2, 28, 22, 0)))
    }

    @Test
    fun previousDateYmdCrossesMonthYearAndLeapDay() {
        assertEquals("20261207", DailyProgramClient.previousDateYmd(beijingEpoch(2026, 12, 8, 0, 21)))
        assertEquals("20261231", DailyProgramClient.previousDateYmd(beijingEpoch(2027, 1, 1, 0, 10)))
        assertEquals("20280229", DailyProgramClient.previousDateYmd(beijingEpoch(2028, 3, 1, 0, 10)))
        assertEquals("20260228", DailyProgramClient.previousDateYmd(beijingEpoch(2026, 3, 1, 0, 10)))
    }

    @Test
    fun pureIntegerCalendarMatchesJavaCalendarAcrossYearsAndBoundaries() {
        val tz = TimeZone.getTimeZone("GMT+8")
        val samples = listOf(
            intArrayOf(1970, 1, 1, 0, 0),
            intArrayOf(1999, 12, 31, 18, 0),
            intArrayOf(2000, 2, 29, 17, 59),
            intArrayOf(2000, 2, 29, 18, 0),
            intArrayOf(2024, 2, 29, 23, 59),
            intArrayOf(2026, 12, 31, 0, 0),
            intArrayOf(2028, 3, 1, 0, 0),
            intArrayOf(2100, 2, 28, 18, 0),
            intArrayOf(2100, 3, 1, 0, 1),
        )
        for (s in samples) {
            val sec = beijingEpoch(s[0], s[1], s[2], s[3], s[4])
            val cal = Calendar.getInstance(tz, Locale.US).apply { timeInMillis = sec * 1000L }
            val expectedDate = String.format(
                Locale.US,
                "%04d%02d%02d",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
            )
            assertEquals(expectedDate, DailyProgramClient.dateYmd(sec))
            assertEquals(beijingEpoch(s[0], s[1], s[2], 0, 0), DailyProgramClient.dayStartSec(sec))

            val prevCal = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
            val expectedPrev = String.format(
                Locale.US,
                "%04d%02d%02d",
                prevCal.get(Calendar.YEAR),
                prevCal.get(Calendar.MONTH) + 1,
                prevCal.get(Calendar.DAY_OF_MONTH),
            )
            assertEquals(expectedPrev, DailyProgramClient.previousDateYmd(sec))

            val targetCal = (cal.clone() as Calendar).apply {
                if (get(Calendar.HOUR_OF_DAY) >= 18) add(Calendar.DAY_OF_MONTH, 1)
            }
            val expectedTarget = String.format(
                Locale.US,
                "%04d%02d%02d",
                targetCal.get(Calendar.YEAR),
                targetCal.get(Calendar.MONTH) + 1,
                targetCal.get(Calendar.DAY_OF_MONTH),
            )
            assertEquals(expectedTarget, DailyProgramClient.targetDateYmd(sec))
        }
    }

    @Test
    fun parseProtobufDecodesSortsAndValidatesBounds() {
        val item2 = encodeItem("第二档", startAt = 1796576760L, endAt = 1796582160L, duration = 0L)
        val item1 = encodeItem("第一档", startAt = 1796573100L, endAt = 1796576760L, duration = 3660L)
        val payload = ByteArrayOutputStream().apply {
            writeVarint(this, ((1 shl 3) or 0).toLong())
            writeVarint(this, 200L)
            // 故意乱序写入，验证解析后会按 startAt 排序
            writeLenField(this, 2, item2)
            writeLenField(this, 2, item1)
            // 附加未知字段（fixed32 / string）验证能安全跳过
            writeVarint(this, ((9 shl 3) or 5).toLong())
            write(byteArrayOf(1, 2, 3, 4))
        }.toByteArray()

        val programs = DailyProgramClient.parseProtobuf(payload)
        assertEquals(2, programs.size)
        assertEquals("第一档", programs[0].title)
        assertEquals(1796573100L, programs[0].startAt)
        assertEquals(3660L, programs[0].durationSec)
        assertEquals("第二档", programs[1].title)
        assertEquals(5400L, programs[1].durationSec)

        // 非 200 状态码拒绝
        val badCode = ByteArrayOutputStream().apply {
            writeVarint(this, ((1 shl 3) or 0).toLong())
            writeVarint(this, 404L)
        }.toByteArray()
        assertThrows(IllegalStateException::class.java) {
            DailyProgramClient.parseProtobuf(badCode)
        }

        // 长度越界的畸形报文安全拒绝
        val truncated = byteArrayOf(0x08, 0xC8.toByte(), 0x01, 0x12, 0x7F, 0x0A, 0x01)
        assertThrows(IllegalStateException::class.java) {
            DailyProgramClient.parseProtobuf(truncated)
        }
    }

    private fun beijingEpoch(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("GMT+8"), Locale.US)
        cal.set(year, month - 1, day, hour, minute, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis / 1000L
    }

    private fun encodeItem(title: String, startAt: Long, endAt: Long, duration: Long): ByteArray {
        return ByteArrayOutputStream().apply {
            writeLenField(this, 2, title.toByteArray(Charsets.UTF_8))
            writeVarint(this, ((3 shl 3) or 0).toLong())
            writeVarint(this, startAt)
            writeVarint(this, ((4 shl 3) or 0).toLong())
            writeVarint(this, endAt)
            if (duration > 0L) {
                writeVarint(this, ((7 shl 3) or 0).toLong())
                writeVarint(this, duration)
            }
        }.toByteArray()
    }

    private fun writeLenField(out: ByteArrayOutputStream, fieldNum: Int, data: ByteArray) {
        writeVarint(out, ((fieldNum shl 3) or 2).toLong())
        writeVarint(out, data.size.toLong())
        out.write(data)
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and -0x80L) != 0L) {
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
        out.write(v.toInt() and 0x7F)
    }
}
