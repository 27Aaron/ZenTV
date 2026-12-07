package com.zentv.app.data

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * 央视频单日全天节目单接口（`capi.yangshipin.cn`，HTTPS + 极简 Protobuf，
 * 单频道约 2 KB）。
 *
 * 仅作深夜跨日兜底：主接口 `TVProgramRecentList` 在临近午夜没给出「下一档」时，
 * 按需拉取当前频道次日（或当日）的节目单，补齐「下一档」预告。
 */
internal object DailyProgramClient {

    private const val URL_TEMPLATE = "https://capi.yangshipin.cn/api/yspepg/program/%s/%s"
    private const val MAX_RESPONSE_BYTES = 256 * 1024
    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_LENGTH_DELIMITED = 2
    private const val WIRE_FIXED32 = 5

    private const val EXPECTED_CODE = 200L
    private const val BEIJING_TZ = "GMT+8"

    fun fetch(pid: String, dateYmd: String): List<Program> {
        val url = String.format(Locale.US, URL_TEMPLATE, pid, dateYmd)
        val raw = Http.getBytes(url, Http.QUICK_TIMEOUT_MS, MAX_RESPONSE_BYTES)
        return parseProtobuf(raw)
    }

    /**
     * 北京时间当天日期 `YYYYMMDD`。用来判断单日节目单缓存是不是已经跨日过期。
     */
    internal fun dateYmd(nowSec: Long): String = formatYmd(beijingCalendar(nowSec))

    /**
     * 应兜底查询的北京时间日期 `YYYYMMDD`：
     * 18:00–23:59 缺下一档说明今日已到尾声，查次日；
     * 00:00–17:59 缺节目说明当日尚未同步，查当日。
     */
    internal fun targetDateYmd(nowSec: Long): String {
        val cal = beijingCalendar(nowSec)
        if (cal.get(Calendar.HOUR_OF_DAY) >= 18) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        return formatYmd(cal)
    }

    /** 北京时间的昨天 `YYYYMMDD`：半夜补「昨天开播、现在还在播」的那档时用 */
    internal fun previousDateYmd(nowSec: Long): String {
        val cal = beijingCalendar(nowSec)
        cal.add(Calendar.DAY_OF_MONTH, -1)
        return formatYmd(cal)
    }

    /** 北京时间当天 0 点的秒数：判断前一天最后一档是不是真的一直播到了午夜 */
    internal fun dayStartSec(nowSec: Long): Long {
        val cal = beijingCalendar(nowSec)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis / 1000L
    }

    private fun beijingCalendar(nowSec: Long): Calendar =
        Calendar.getInstance(TimeZone.getTimeZone(BEIJING_TZ), Locale.US).apply {
            timeInMillis = nowSec * 1000L
        }

    private fun formatYmd(cal: Calendar): String = String.format(
        Locale.US,
        "%04d%02d%02d",
        cal.get(Calendar.YEAR),
        cal.get(Calendar.MONTH) + 1,
        cal.get(Calendar.DAY_OF_MONTH),
    )

    /**
     * 解码单日节目单 Protobuf（全边界校验，恶意或截断报文安全抛 [IllegalStateException]）：
     * - 外层：field 1 = code (200)，field 2 = repeated ProgramItem；
     * - ProgramItem：field 2 = title，field 3 = startAt，field 4 = endAt，field 7 = durationSec。
     */
    internal fun parseProtobuf(bytes: ByteArray): List<Program> {
        val reader = ProtoReader(bytes, 0, bytes.size)
        var code = -1L
        val result = ArrayList<Program>()
        while (reader.hasRemaining()) {
            val tag = reader.readVarint()
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            when {
                fieldNum == 1 && wireType == WIRE_VARINT -> code = reader.readVarint()
                fieldNum == 2 && wireType == WIRE_LENGTH_DELIMITED -> {
                    val len = reader.readLength()
                    val start = reader.pos
                    reader.skipBytes(len)
                    parseProgramItem(bytes, start, len)?.let { result.add(it) }
                }
                else -> reader.skipField(wireType)
            }
        }
        if (code != EXPECTED_CODE) {
            throw IllegalStateException("日节目单返回异常 code=$code")
        }
        result.sortBy { it.startAt }
        return result
    }

    private fun parseProgramItem(bytes: ByteArray, offset: Int, length: Int): Program? {
        val reader = ProtoReader(bytes, offset, length)
        var title = ""
        var startAt = 0L
        var endAt = 0L
        var duration = 0L
        while (reader.hasRemaining()) {
            val tag = reader.readVarint()
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            when {
                fieldNum == 2 && wireType == WIRE_LENGTH_DELIMITED -> title = reader.readString().trim()
                fieldNum == 3 && wireType == WIRE_VARINT -> startAt = reader.readVarint()
                fieldNum == 4 && wireType == WIRE_VARINT -> endAt = reader.readVarint()
                fieldNum == 7 && wireType == WIRE_VARINT -> duration = reader.readVarint()
                else -> reader.skipField(wireType)
            }
        }
        val effectiveDuration = when {
            duration > 0L -> duration
            endAt > startAt -> endAt - startAt
            else -> 0L
        }
        if (title.isBlank() || startAt <= 0L || effectiveDuration <= 0L) return null
        if (startAt > Long.MAX_VALUE - effectiveDuration) return null
        return Program(title, startAt, effectiveDuration)
    }

    private class ProtoReader(
        private val buf: ByteArray,
        offset: Int,
        length: Int,
    ) {
        var pos: Int = offset
            private set
        private val limit: Int = offset + length

        fun hasRemaining(): Boolean = pos < limit

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (pos >= limit) throw IllegalStateException("protobuf varint 截断")
                val b = buf[pos++].toInt()
                val bits = b and 0x7F
                // 第 10 个字节只剩 bit 0 有效，再多的位是溢出，不能悄悄丢掉
                if (shift == 63 && bits > 1) throw IllegalStateException("protobuf varint 溢出")
                result = result or (bits.toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalStateException("protobuf varint 超长")
        }

        fun readLength(): Int {
            val raw = readVarint()
            if (raw < 0L || raw > (limit - pos).toLong()) {
                throw IllegalStateException("protobuf 长度越界: $raw")
            }
            return raw.toInt()
        }

        fun readString(): String {
            val len = readLength()
            val start = pos
            pos += len
            return String(buf, start, len, Charsets.UTF_8)
        }

        fun skipBytes(len: Int) {
            if (len < 0 || len > limit - pos) throw IllegalStateException("protobuf 跳过越界: $len")
            pos += len
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> readVarint()
                WIRE_FIXED64 -> skipBytes(8)
                WIRE_LENGTH_DELIMITED -> skipBytes(readLength())
                WIRE_FIXED32 -> skipBytes(4)
                else -> throw IllegalStateException("不支持的 protobuf wireType=$wireType")
            }
        }
    }
}
