package com.zentv.app.data

/**
 * 央视频单日全天节目单接口（`capi.yangshipin.cn`，HTTPS + 极简 Protobuf，
 * 单频道约 2 KB）。
 *
 * 仅作深夜跨日兜底：主接口 `TVProgramRecentList` 在临近午夜没给出「下一档」时，
 * 按需拉取当前频道次日（或当日）的节目单，补齐「下一档」预告。
 */
internal object DailyProgramClient {

    private const val MAX_RESPONSE_BYTES = 256 * 1024
    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_LENGTH_DELIMITED = 2
    private const val WIRE_FIXED32 = 5

    private const val EXPECTED_CODE = 200L
    private const val BEIJING_OFFSET_SEC = 8 * 3600L
    private const val DAY_SEC = 86_400L

    fun fetch(pid: String, dateYmd: String): List<Program> {
        val raw = Http.getBytes(
            "https://capi.yangshipin.cn/api/yspepg/program/$pid/$dateYmd",
            Http.QUICK_TIMEOUT_MS,
            MAX_RESPONSE_BYTES,
        )
        return parseProtobuf(raw)
    }

    /** 北京时间整天序号（1970-01-01 为 0），供跨日清理节流使用 */
    internal fun beijingDay(nowSec: Long): Long = (nowSec + BEIJING_OFFSET_SEC).floorDiv(DAY_SEC)

    /**
     * 北京时间当天日期 `YYYYMMDD`。用来判断单日节目单缓存是不是已经跨日过期。
     */
    internal fun dateYmd(nowSec: Long): String = epochDayToYmd(beijingDay(nowSec))

    /**
     * 应兜底查询的北京时间日期 `YYYYMMDD`：
     * 18:00–23:59 缺下一档说明今日已到尾声，查次日；
     * 00:00–17:59 缺节目说明当日尚未同步，查当日。
     */
    internal fun targetDateYmd(nowSec: Long): String {
        val shifted = nowSec + BEIJING_OFFSET_SEC
        val day = shifted.floorDiv(DAY_SEC)
        val hour = (shifted.mod(DAY_SEC) / 3600L).toInt()
        return epochDayToYmd(if (hour >= 18) day + 1L else day)
    }

    /** 北京时间的昨天 `YYYYMMDD`：半夜补「昨天开播、现在还在播」的那档时用 */
    internal fun previousDateYmd(nowSec: Long): String = epochDayToYmd(beijingDay(nowSec) - 1L)

    /** 北京时间当天 0 点的秒数：判断前一天最后一档是不是真的一直播到了午夜 */
    internal fun dayStartSec(nowSec: Long): Long = beijingDay(nowSec) * DAY_SEC - BEIJING_OFFSET_SEC

    /** Howard Hinnant 纯整数格里高利历转换（兼容 API 21，零 Calendar/TimeZone/Formatter 分配） */
    private fun epochDayToYmd(epochDay: Long): String {
        val z = epochDay + 719_468L
        val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
        val doe = z - era * 146_097L
        val yoe = (doe - doe / 1_460L + doe / 36_524L - doe / 146_096L) / 365L
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
        val mp = (5L * doy + 2L) / 153L
        val d = doy - (153L * mp + 2L) / 5L + 1L
        val m = mp + if (mp < 10L) 3L else -9L
        val y = yoe + era * 400L + if (m <= 2L) 1L else 0L
        return (y * 10_000L + m * 100L + d).toString()
    }

    /**
     * 解码单日节目单 Protobuf（全边界校验，恶意或截断报文安全抛 [IllegalStateException]）：
     * - 外层：field 1 = code (200)，field 2 = repeated ProgramItem；
     * - ProgramItem：field 2 = title，field 3 = startAt，field 4 = endAt，field 7 = durationSec。
     */
    internal fun parseProtobuf(bytes: ByteArray): List<Program> {
        val reader = ProtoReader(bytes)
        var code = -1L
        val result = ArrayList<Program>()
        while (reader.pos < bytes.size) {
            val tag = reader.readVarint(bytes.size)
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            when {
                fieldNum == 1 && wireType == WIRE_VARINT -> code = reader.readVarint(bytes.size)
                fieldNum == 2 && wireType == WIRE_LENGTH_DELIMITED -> {
                    val len = reader.readLength(bytes.size)
                    val itemEnd = reader.pos + len
                    parseProgramItem(reader, itemEnd)?.let { result.add(it) }
                }
                else -> reader.skipField(wireType, bytes.size)
            }
        }
        if (code != EXPECTED_CODE) {
            throw IllegalStateException("日节目单返回异常 code=$code")
        }
        result.sortBy { it.startAt }
        return result
    }

    private fun parseProgramItem(reader: ProtoReader, itemEnd: Int): Program? {
        var title = ""
        var startAt = 0L
        var endAt = 0L
        var duration = 0L
        while (reader.pos < itemEnd) {
            val tag = reader.readVarint(itemEnd)
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            when {
                fieldNum == 2 && wireType == WIRE_LENGTH_DELIMITED -> title = reader.readString(itemEnd)
                fieldNum == 3 && wireType == WIRE_VARINT -> startAt = reader.readVarint(itemEnd)
                fieldNum == 4 && wireType == WIRE_VARINT -> endAt = reader.readVarint(itemEnd)
                fieldNum == 7 && wireType == WIRE_VARINT -> duration = reader.readVarint(itemEnd)
                else -> reader.skipField(wireType, itemEnd)
            }
        }
        val effectiveDuration = when {
            duration > 0L -> duration
            endAt > startAt -> endAt - startAt
            else -> 0L
        }
        return ProgramClient.validProgram(title, startAt, effectiveDuration)
    }

    private class ProtoReader(private val buf: ByteArray) {
        var pos: Int = 0
            private set

        fun readVarint(limit: Int): Long {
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

        fun readLength(limit: Int): Int {
            val raw = readVarint(limit)
            if (raw < 0L || raw > (limit - pos).toLong()) {
                throw IllegalStateException("protobuf 长度越界: $raw")
            }
            return raw.toInt()
        }

        fun readString(limit: Int): String {
            val len = readLength(limit)
            val start = pos
            pos += len
            return String(buf, start, len, Charsets.UTF_8)
        }

        fun skipBytes(len: Int, limit: Int) {
            if (len < 0 || len > limit - pos) throw IllegalStateException("protobuf 跳过越界: $len")
            pos += len
        }

        fun skipField(wireType: Int, limit: Int) {
            when (wireType) {
                WIRE_VARINT -> readVarint(limit)
                WIRE_FIXED64 -> skipBytes(8, limit)
                WIRE_LENGTH_DELIMITED -> skipBytes(readLength(limit), limit)
                WIRE_FIXED32 -> skipBytes(4, limit)
                else -> throw IllegalStateException("不支持的 protobuf wireType=$wireType")
            }
        }
    }
}
