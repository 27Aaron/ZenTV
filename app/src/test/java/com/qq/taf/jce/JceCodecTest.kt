package com.qq.taf.jce

import com.tencent.videolite.android.datamodel.cctvjce.QUA
import com.tencent.videolite.android.datamodel.cctvjce.RequestCommand
import com.tencent.videolite.android.datamodel.cctvjce.RequestHead
import com.tencent.videolite.android.datamodel.cctvjce.ResponseCommand
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramInfo
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramRecentListRequest
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramRecentListResponse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JCE 编解码的回归测试：在电脑上跑，不进安装包。
 *
 *     ./gradlew :app:testDebugUnitTest
 *
 * 线上格式的依据是 TAF 的 JCE 协议：字段头一个字节（低 4 位类型、高 4 位 tag，
 * tag 是 15 时再跟一个字节），数值能塞进更小的类型就写成更小的类型，0 写成 ZERO_TAG。
 */
class JceCodecTest {

    // ---- 供测试用的结构体 ----

    private class Point(var x: Int = 0, var y: Int = 0) : JceStruct() {
        override fun writeTo(output: JceOutputStream) {
            output.writeInt(x, 0)
            output.writeInt(y, 1)
        }

        override fun readFrom(input: JceInputStream) {
            x = input.readInt(0, true)
            y = input.readInt(1, true)
        }
    }

    /** 把每种类型都摆上去的结构体，字段 tag 从 0 到 10 */
    private class Everything(
        var b: Byte = 0,
        var s: Int = 0,
        var i: Int = 0,
        var l: Long = 0,
        var f: Float = 0f,
        var d: Double = 0.0,
        var str: String = "",
        var bytes: ByteArray = ByteArray(0),
        var list: List<String> = emptyList(),
        var map: Map<String, List<Point>> = emptyMap(),
        var inner: Point? = null,
    ) : JceStruct() {
        override fun writeTo(output: JceOutputStream) {
            output.writeByte(b, 0)
            output.writeShort(s.toShort(), 1)
            output.writeInt(i, 2)
            output.writeLong(l, 3)
            output.writeFloat(f, 4)
            output.writeDouble(d, 5)
            output.writeString(str, 6)
            output.writeBytes(bytes, 7)
            output.writeList(list, 8)
            output.writeMap(map, 9)
            inner?.let { output.writeStruct(it, 10) }
        }

        override fun readFrom(input: JceInputStream) {
            b = input.readByte(0, true)
            s = input.readInt(1, true)
            i = input.readInt(2, true)
            l = input.readLong(3, true)
            f = input.readFloat(4, true)
            d = input.readDouble(5, true)
            str = input.readString(6, true) ?: ""
            bytes = input.readBytes(7, true) ?: ByteArray(0)
            list = input.readList(8, true) { it.readString(0, true) ?: "" } ?: emptyList()
            map = input.readMap(
                9, true,
                { it.readString(0, true) ?: "" },
                { it.readList(1, true) { s -> s.readStruct(0) { Point() } } ?: emptyList() },
            )
            inner = input.readStructOrNull(10) { Point() }
        }
    }

    /** 只取 [Everything] 里几个字段：中间不认识的字段都得跳过去 */
    private class Sparse : JceStruct() {
        var i = 0
        var d = 0.0
        var mapKeys = emptyList<String>()
        var absentString: String? = "x"
        var absentBoolean = true
        var absentStruct: Point? = Point()

        override fun writeTo(output: JceOutputStream) = Unit

        override fun readFrom(input: JceInputStream) {
            i = input.readInt(2, true)
            d = input.readDouble(5, true)
            val map = input.readMap(
                9, true,
                { it.readString(0, true) ?: "" },
                {
                    // 字典的值得照实读掉，不然下一个键就从错的地方开始读
                    it.readList(1, true) { s -> s.readStruct(0) { Point() } }
                    0
                },
            )
            mapKeys = map.keys.toList()
            // 后面没有了：最外层的结构体不带结束标记，数据到头就是「字段不存在」
            absentString = input.readString(20, false)
            absentBoolean = input.readBoolean(21, false)
            absentStruct = input.readStructOrNull(22) { Point() }
        }
    }

    /** 只认 tag 0 的读法：写的时候多写了字段，靠它验「没读的尾巴要跳过去」 */
    private class FirstOnly : JceStruct() {
        var first = 0
        override fun writeTo(output: JceOutputStream) = Unit
        override fun readFrom(input: JceInputStream) {
            first = input.readInt(0, true)
        }
    }

    /** 在内层结构体里找 tag 7：内层没有，不能越过内层的结束标记去拿外层的 */
    private class LookingForSeven : JceStruct() {
        var seven = -1
        override fun writeTo(output: JceOutputStream) = Unit
        override fun readFrom(input: JceInputStream) {
            seven = input.readInt(7, false)
        }
    }

    // ---- 工具 ----

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun encode(struct: JceStruct): ByteArray {
        val os = JceOutputStream()
        struct.writeTo(os)
        return os.toByteArray()
    }

    private fun expectDecodeError(bytes: ByteArray, block: (JceInputStream) -> Unit) {
        val shown = bytes.take(16).joinToString(" ") { "%02X".format(it.toInt() and 255) } +
            if (bytes.size > 16) " … (${bytes.size} bytes)" else ""
        try {
            block(JceInputStream(bytes))
            fail("应该抛 JceDecodeException：$shown")
        } catch (e: JceDecodeException) {
        }
    }

    private fun sample(): Everything = Everything(
        b = -7,
        s = 300,
        i = 100000,
        l = 1L shl 40,
        f = 1.5f,
        d = 2.25,
        str = "新闻直播室 ABC",
        bytes = byteArrayOf(1, 2, 3, -1),
        list = listOf("甲", "", "丙"),
        map = linkedMapOf("600001859" to listOf(Point(1, 2), Point(-3, 4)), "" to emptyList()),
        inner = Point(7, 8),
    )

    // ---- 线上格式 ----

    @Test
    fun wireFormatMatchesJceSpec() {
        val os = JceOutputStream()
        os.writeInt(0, 0)
        os.writeInt(5, 0)
        os.writeInt(-1, 0)
        os.writeInt(1000, 2)
        os.writeLong(1L shl 33, 3)
        os.writeString("ab", 0)
        os.writeBoolean(true, 15)
        os.writeByte(9, 16)
        assertArrayEquals(
            bytes(
                0x0C, // 0：ZERO_TAG
                0x00, 0x05, // 5：BYTE
                0x00, 0xFF, // -1：BYTE
                0x21, 0x03, 0xE8, // 1000：SHORT，tag 2
                0x33, 0, 0, 0, 2, 0, 0, 0, 0, // 2^33：LONG（大端），tag 3
                0x06, 0x02, 'a'.code, 'b'.code, // 字符串：长度占一个字节
                0xF0, 0x0F, 0x01, // tag 15 的字段头要两个字节（F0 0F），值是 BYTE 1
                0xF0, 0x10, 0x09, // tag 16，值是 BYTE 9
            ),
            os.toByteArray(),
        )
    }

    @Test
    fun zeroValuesTakeOneByte() {
        val os = JceOutputStream()
        os.writeInt(0, 0)
        os.writeLong(0, 1)
        os.writeString("", 2)
        // 空串不是 0，照常是「长度 0」
        assertArrayEquals(bytes(0x0C, 0x1C, 0x26, 0x00), os.toByteArray())
    }

    // ---- 各种类型来回 ----

    @Test
    fun everyTypeSurvivesRoundTrip() {
        val back = Everything()
        decodeInto(encode(sample())) { back.readFrom(it) }

        val want = sample()
        assertEquals(want.b, back.b)
        assertEquals(want.s, back.s)
        assertEquals(want.i, back.i)
        assertEquals(want.l, back.l)
        assertEquals(want.f, back.f, 0f)
        assertEquals(want.d, back.d, 0.0)
        assertEquals(want.str, back.str)
        assertArrayEquals(want.bytes, back.bytes)
        assertEquals(want.list, back.list)
        assertEquals(listOf("600001859", ""), back.map.keys.toList())
        assertEquals(listOf("x=1 y=2", "x=-3 y=4"), back.map.getValue("600001859").map { "x=${it.x} y=${it.y}" })
        assertTrue(back.map.getValue("").isEmpty())
        assertEquals("x=7 y=8", back.inner?.let { "x=${it.x} y=${it.y}" })
    }

    @Test
    fun numericBoundariesPickTheSmallestType() {
        val values = intArrayOf(Int.MIN_VALUE, -32769, -32768, -129, -128, -1, 0, 1, 127, 128, 32767, 32768, Int.MAX_VALUE)
        for (value in values) {
            val os = JceOutputStream()
            os.writeInt(value, 0)
            os.writeLong(value.toLong(), 1)
            decodeInto(os.toByteArray()) { input ->
                assertEquals(value, input.readInt(0, true))
                assertEquals(value.toLong(), input.readLong(1, true))
            }
        }
        val os = JceOutputStream()
        os.writeLong(Long.MIN_VALUE, 0)
        os.writeLong(Long.MAX_VALUE, 1)
        decodeInto(os.toByteArray()) { input ->
            assertEquals(Long.MIN_VALUE, input.readLong(0, true))
            assertEquals(Long.MAX_VALUE, input.readLong(1, true))
        }
    }

    @Test
    fun widerTypesAreAcceptedWhereNarrowerAreAsked() {
        val os = JceOutputStream()
        os.writeInt(70000, 0) // 写出来是 INT
        os.writeInt(1234, 1) // 写出来是 SHORT
        os.writeShort(7, 2) // 写出来是 BYTE
        decodeInto(os.toByteArray()) { input ->
            assertEquals(70000L, input.readLong(0, true))
            assertEquals(1234, input.readLong(1, true))
            assertEquals(7L, input.readLong(2, true))
        }
        // 浮点跟整数、双精度跟单精度在协议里是不同的类型，不互相兼容
        expectDecodeError(encode(object : JceStruct() {
            override fun writeTo(output: JceOutputStream) = output.writeDouble(7.0, 0)
            override fun readFrom(input: JceInputStream) = Unit
        })) { it.readFloat(0, true) }
        expectDecodeError(bytes(0x00, 0x07)) { it.readFloat(0, true) }
    }

    @Test
    fun stringsCrossTheLengthBoundaries() {
        for (length in intArrayOf(0, 1, 255, 256, 1000)) {
            // 凑出正好 length 个字节，末尾带一个汉字（UTF-8 里占 3 个字节）
            val text = when {
                length == 0 -> ""
                length < 3 -> "a".repeat(length)
                else -> "a".repeat(length - 3) + "节"
            }
            val os = JceOutputStream()
            os.writeString(text, 0)
            // 长度超过 255 改用四个字节的长度
            assertEquals(length > 255, os.toByteArray()[0].toInt() and 15 == TYPE_STRING4)
            decodeInto(os.toByteArray()) { assertEquals(text, it.readString(0, true)) }
        }
    }

    @Test
    fun byteArrayAcceptsBothEncodings() {
        // 本地写出来的是 SIMPLE_LIST（C++ 那一版的样子）：头、元素类型、长度、内容
        val os = JceOutputStream()
        os.writeBytes(byteArrayOf(9, 8, 7), 0)
        val written = os.toByteArray()
        assertArrayEquals(bytes(0x0D, 0x00, 0x00, 0x03, 9, 8, 7), written)
        decodeInto(written) { input -> assertArrayEquals(byteArrayOf(9, 8, 7), input.readBytes(0, true)!!) }

        // Java 那一版写 byte[] 用的是 LIST + 每个字节各带一个头（0 写成 ZERO_TAG），也得认
        decodeInto(bytes(0x09, 0x00, 0x03, 0x00, 0x09, 0x00, 0x08, 0x0C)) { input ->
            assertArrayEquals(byteArrayOf(9, 8, 0), input.readBytes(0, true)!!)
        }
    }

    @Test
    fun tagsAtAndAboveFifteenUseTwoByteHeads() {
        val os = JceOutputStream()
        os.writeInt(1, 14)
        os.writeInt(2, 15)
        os.writeInt(3, 255)
        assertArrayEquals(bytes(0xE0, 0x01, 0xF0, 0x0F, 0x02, 0xF0, 0xFF, 0x03), os.toByteArray())
        decodeInto(os.toByteArray()) { input ->
            assertEquals(1, input.readInt(14, true))
            assertEquals(2, input.readInt(15, true))
            assertEquals(3, input.readInt(255, true))
        }
    }

    // ---- 可选字段、跳字段 ----

    @Test
    fun absentOptionalFieldsFallBackToDefaults() {
        // 一个字段都没有：可选的全是默认值，必有的报错
        decodeInto(ByteArray(0)) { input ->
            assertEquals(0, input.readInt(0, false))
            assertEquals(0L, input.readLong(1, false))
            assertNull(input.readString(2, false))
            assertNull(input.readBytes(3, false))
            assertNull(input.readList(4, false) { it.readInt(0, true) })
            assertTrue(input.readMap(5, false, { it.readInt(0, true) }, { it.readInt(1, true) }).isEmpty())
            assertNull(input.readStructOrNull(6) { Point() })
        }
        expectDecodeError(ByteArray(0)) { it.readInt(0, true) }
        expectDecodeError(ByteArray(0)) { it.readString(0, true) }
        expectDecodeError(ByteArray(0)) { it.readStruct(0) { Point() } }
        expectDecodeError(ByteArray(0)) { input -> input.readList(0, true) { it.readInt(0, true) } }
    }

    @Test
    fun unknownFieldsAreSkippedToReachLaterTags() {
        val sparse = Sparse()
        decodeInto(encode(sample())) { sparse.readFrom(it) }
        assertEquals(100000, sparse.i)
        assertEquals(2.25, sparse.d, 0.0)
        assertEquals(listOf("600001859", ""), sparse.mapKeys)
        assertNull(sparse.absentString)
        assertEquals(false, sparse.absentBoolean)
        assertNull(sparse.absentStruct)
    }

    @Test
    fun fieldsAreReadInAscendingTagOrder() {
        val os = JceOutputStream()
        os.writeInt(1, 0)
        os.writeInt(2, 5)
        decodeInto(os.toByteArray()) { input ->
            assertEquals(2, input.readInt(5, true))
            // 已经读到 tag 5 了，再要 tag 0 就是「没有」，不会倒回去
            assertEquals(0, input.readInt(0, false))
        }
    }

    @Test
    fun structEndStopsTheSearchInsideANestedStruct() {
        val os = JceOutputStream()
        os.writeStruct(Point(1, 2), 0)
        os.writeInt(99, 7)
        val inner = LookingForSeven()
        val outer = object : JceStruct() {
            var seven = 0
            override fun writeTo(output: JceOutputStream) = Unit
            override fun readFrom(input: JceInputStream) {
                // 内层没有 tag 7：读到内层的结束标记就该停下，不能拿外层那个 99 顶上
                assertEquals(0, input.readStruct(0) { inner }.seven)
                seven = input.readInt(7, false)
            }
        }
        decodeInto(os.toByteArray()) { outer.readFrom(it) }
        // 内层读干净之后，外层的 tag 7 照常读得到
        assertEquals(99, outer.seven)
    }

    @Test
    fun unreadTailInsideStructIsSkipped() {
        // 内层比读的一方认识的字段多：多出来的要在读完之后跳过去，不能留在流上
        val inner = object : JceStruct() {
            override fun writeTo(output: JceOutputStream) {
                output.writeInt(1, 0)
                output.writeString("尾巴", 1)
                output.writeList(listOf(1, 2, 3), 2)
                output.writeBytes(byteArrayOf(5), 3)
                output.writeStruct(Point(4, 5), 4)
                output.writeMap(mapOf("k" to 1), 5)
            }

            override fun readFrom(input: JceInputStream) = Unit
        }
        val os = JceOutputStream()
        os.writeStruct(inner, 0)
        os.writeInt(42, 1)
        decodeInto(os.toByteArray()) { input ->
            assertEquals(1, input.readStruct(0) { FirstOnly() }.first)
            assertEquals(42, input.readInt(1, true))
        }
    }

    // ---- 节目单真正用到的报文 ----

    @Test
    fun programGuideMessagesRoundTrip() {
        // 请求：和 ProgramClient 拼的是同一副样子。最外层的结构体不带结束标记
        val head = RequestHead().apply {
            requestId = -1
            cmdId = 25801
            appId = "1200013"
            guid = "0123456789abcdef0123456789abcdef"
            qua = QUA().apply { clientKey = "key" }
            oemPlatform = 0
        }
        val request = TVProgramRecentListRequest().apply { tvpids = listOf("600001859", "600001801") }
        val wire = encode(RequestCommand().apply {
            this.head = head
            body = encode(request)
        })

        val command = RequestCommand()
        decodeInto(wire) { command.readFrom(it) }
        assertEquals(-1, command.head.requestId)
        assertEquals(25801, command.head.cmdId)
        assertEquals("1200013", command.head.appId)
        assertEquals("0123456789abcdef0123456789abcdef", command.head.guid)
        assertEquals("key", command.head.qua?.clientKey)
        val decodedRequest = TVProgramRecentListRequest()
        decodeInto(command.body!!) { decodedRequest.readFrom(it) }
        assertEquals(listOf("600001859", "600001801"), decodedRequest.tvpids)

        // 应答：字典的值是结构体列表
        val response = TVProgramRecentListResponse().apply {
            errMsg = ""
            intervalSec = 180
            programInfos = linkedMapOf(
                "600001859" to listOf(
                    TVProgramInfo().apply { title = "新闻联播"; programTitle = ""; startTimestamp = 1700000000; duration = 1800 },
                    TVProgramInfo().apply { title = "天气预报"; startTimestamp = 1700001800; duration = 600 },
                ),
                "600001801" to emptyList(),
            )
        }
        val decodedCommand = ResponseCommand()
        decodeInto(encode(ResponseCommand().apply {
            this.head = com.tencent.videolite.android.datamodel.cctvjce.ResponseHead().apply {
                requestId = -1
                cmdId = 25801
                sUserid = ""
            }
            body = encode(response)
        })) { decodedCommand.readFrom(it) }
        assertEquals(0, decodedCommand.head?.errCode)
        val decoded = TVProgramRecentListResponse()
        decodeInto(decodedCommand.body!!) { decoded.readFrom(it) }
        assertEquals(180L, decoded.intervalSec)
        assertEquals(listOf("新闻联播", "天气预报"), decoded.programInfos.getValue("600001859").map { it.title })
        assertEquals(1800L, decoded.programInfos.getValue("600001859")[0].duration)
        assertTrue(decoded.programInfos.getValue("600001801").isEmpty())
    }

    // ---- 坏报文 ----

    @Test
    fun truncatedMessagesAreRejected() {
        val bytes = encode(sample())
        val innerSize = 6 // 末尾那个子结构体：头 + 两个 int + 结束标记
        // 除了正好少掉整个可选的子结构体，少任何一个字节都解不出来
        for (cut in 0 until bytes.size - innerSize) {
            expectDecodeError(bytes.copyOf(cut)) { Everything().readFrom(it) }
        }
        val back = Everything()
        decodeInto(bytes.copyOf(bytes.size - innerSize)) { back.readFrom(it) }
        assertNull(back.inner)
        assertEquals(sample().str, back.str)
    }

    @Test
    fun hugeSizesAreRejectedWithoutAllocating() {
        // STRING4，长度写的是 2^31 - 1
        expectDecodeError(bytes(0x07, 0x7F, 0x7F, 0x7F, 0x7F)) { it.readString(0, true) }
        // LIST，长度是 -1
        expectDecodeError(bytes(0x09, 0x00, 0xFF)) { input -> input.readList(0, true) { it.readInt(0, true) } }
        // LIST，长度是 2^31 - 1
        expectDecodeError(bytes(0x09, 0x02, 0x7F, 0x7F, 0x7F, 0x7F)) { input -> input.readList(0, true) { it.readInt(0, true) } }
        // SIMPLE_LIST 的长度比剩下的字节多
        expectDecodeError(bytes(0x0D, 0x00, 0x00, 0x05, 0x01, 0x02)) { it.readBytes(0, true) }
        // MAP 的长度是负的
        expectDecodeError(bytes(0x08, 0x00, 0xFF)) { input ->
            input.readMap(0, true, { it.readInt(0, true) }, { it.readInt(1, true) })
        }
    }

    @Test
    fun hugeSizesWhileSkippingAreRejected() {
        // tag 0 是个长度离谱的 LIST，要读的是 tag 1，得先跳过它
        expectDecodeError(bytes(0x09, 0x02, 0x7F, 0x7F, 0x7F, 0x7F)) { it.readInt(1, false) }
        // STRING1 说有 64 个字节，实际只剩 1 个
        expectDecodeError(bytes(0x06, 0x40, 0x01)) { it.readInt(1, false) }
        // STRING4 说有 64 个字节，实际只剩 1 个
        expectDecodeError(bytes(0x07, 0x00, 0x00, 0x00, 0x40, 0x01)) { it.readInt(1, false) }
    }

    @Test
    fun unknownTypesAndMismatchesAreRejected() {
        // 类型 15 没有定义
        expectDecodeError(bytes(0x0F, 0x00)) { it.readInt(0, true) }
        expectDecodeError(bytes(0x0F, 0x00)) { it.readInt(1, false) }
        // 值的类型跟要的对不上
        expectDecodeError(bytes(0x06, 0x01, 0x41)) { it.readInt(0, true) }
        expectDecodeError(bytes(0x00, 0x01)) { it.readString(0, true) }
        // 声明是结构体，实际不是
        expectDecodeError(bytes(0x00, 0x01)) { it.readStruct(0) { Point() } }
    }

    @Test
    fun structWithoutEndMarkerIsRejected() {
        // 结构体开始 + 一个 int，然后数据到头了
        expectDecodeError(bytes(0x0A, 0x00, 0x01)) { it.readStruct(0) { Point() } }
        // 字段自己被截断了：int 的头在，值不在
        expectDecodeError(bytes(0x0A, 0x00, 0x01, 0x10)) { it.readStruct(0) { Point() } }
    }

    @Test
    fun runawayNestingIsRejectedWithoutOverflowingTheStack() {
        // 一整串「结构体开始」，一个结束标记都没有
        expectDecodeError(ByteArray(100_000) { TYPE_STRUCT_BEGIN.toByte() }) { it.readInt(1, false) }
    }

    @Test
    fun negativeTagIsRejectedWhenWriting() {
        try {
            JceOutputStream().writeInt(1, -1)
            fail("应该抛 JceEncodeException")
        } catch (e: JceEncodeException) {
        }
    }

    // ---- 反例回归与随机属性测试 ----

    @Test
    fun skippingTruncatedFixedWidthFieldsThrowsJceDecodeException() {
        // 之前 skip() 缺少边界检查，跳过被截断的定长字段会抛
        // IllegalArgumentException 而非 JceDecodeException
        val truncatedFixedTypes = listOf(
            bytes(TYPE_BYTE),
            bytes(TYPE_SHORT, 0x01),
            bytes(TYPE_INT, 0x01, 0x02),
            bytes(TYPE_LONG, 0x01, 0x02, 0x03, 0x04),
            bytes(TYPE_FLOAT, 0x01),
            bytes(TYPE_DOUBLE, 0x01, 0x02, 0x03),
        )
        for (raw in truncatedFixedTypes) {
            expectDecodeError(raw) { it.readInt(1, false) }
        }
    }

    @Test
    fun deeplyNestedListAndMapSkipsDoNotOverflowStack() {
        // 之前 skipField(TYPE_LIST / TYPE_MAP) 未计入 MAX_DEPTH，
        // 30KB 恶意报文即可触发 StackOverflowError
        val nestedList = ByteArray(30_000) { i ->
            when (i % 3) {
                0 -> TYPE_LIST.toByte()
                1 -> TYPE_BYTE.toByte()
                else -> 1
            }
        }
        expectDecodeError(nestedList) { it.readInt(1, false) }

        val nestedMap = ByteArray(40_000) { i ->
            when (i % 4) {
                0 -> TYPE_MAP.toByte()
                1 -> TYPE_BYTE.toByte()
                2 -> 1
                else -> TYPE_ZERO.toByte()
            }
        }
        expectDecodeError(nestedMap) { it.readInt(1, false) }
    }

    @Test
    fun structEndInsideSkippedCollectionIsRejected() {
        // 之前 skipField(TYPE_STRUCT_END) 直接返回 Unit，导致列表吞掉外层结构体的结束标记。
        // 列表必须放在 tag > 0 的位置、由一个不读字段的结构体去跳过，才会真的走进 skipField(TYPE_LIST)；
        // 以前列表在 tag 0，readInt(0) 先因类型不匹配抛错，这个测试根本没测到要测的分支。
        val crafted = bytes(
            TYPE_STRUCT_BEGIN,
            TYPE_LIST or (1 shl 4), 0x01, 0x00, 0x02, // tag 1 的列表，长度 2（short）
            TYPE_STRUCT_END, TYPE_ZERO, // 列表元素里混进了不该出现的 STRUCT_END
            TYPE_STRUCT_END, // 外层结构体结束
        )
        expectDecodeError(crafted) {
            it.readStruct(0) {
                object : JceStruct() {
                    override fun writeTo(output: JceOutputStream) = Unit
                    override fun readFrom(input: JceInputStream) = Unit
                }
            }
        }
    }

    @Test
    fun truncatedTwoByteHeaderIsRejectedEvenForOptionalField() {
        // 之前 peekHead 看到 0xF0 缺第二字节时返回 null，被静默当成「字段不存在」
        expectDecodeError(bytes(0xF0)) { it.readInt(15, false) }
    }

    @Test
    fun tagAbove255IsRejectedWhenWriting() {
        try {
            JceOutputStream().writeInt(1, 256)
            fail("tag >= 256 应该抛 JceEncodeException")
        } catch (_: JceEncodeException) {
        }
    }

    @Test
    fun propertyRandomAndMutatedBytesNeverThrowUnexpectedExceptions() {
        // 总安全属性：任意随机字节流或被变异的合法报文，只能正常返回或抛 JceDecodeException，
        // 不能抛 IllegalArgumentException / BufferUnderflowException /
        // IndexOutOfBounds / StackOverflow / OOM
        val rng = java.util.Random(0xC0DEC2026L)
        val valid = encode(sample())
        repeat(1000) { trial ->
            val payload = if (trial % 2 == 0) {
                ByteArray(rng.nextInt(128)) { rng.nextInt(256).toByte() }
            } else {
                val copy = valid.copyOf(rng.nextInt(valid.size + 1))
                repeat(rng.nextInt(5)) {
                    if (copy.isNotEmpty()) copy[rng.nextInt(copy.size)] = rng.nextInt(256).toByte()
                }
                copy
            }
            val decoders: List<(JceInputStream) -> Unit> = listOf(
                { Everything().readFrom(it) },
                { ResponseCommand().readFrom(it) },
                { TVProgramRecentListResponse().readFrom(it) },
                { it.readInt(rng.nextInt(256), false) },
                { it.readString(rng.nextInt(256), false) },
            )
            for (decode in decoders) {
                try {
                    decode(JceInputStream(payload))
                } catch (_: JceDecodeException) {
                    // 合法拒收
                } catch (t: Throwable) {
                    fail("trial=$trial threw ${t.javaClass.name}: ${t.message}")
                }
            }
        }
    }

    @Test
    fun propertyRoundTripAllTagsAndBoundaryValues() {
        val rng = java.util.Random(0xBEEF1234L)
        val edgeInts = intArrayOf(Int.MIN_VALUE, -32769, -32768, -129, -128, -1, 0, 1, 127, 128, 32767, 32768, Int.MAX_VALUE)
        val edgeLongs = longArrayOf(Long.MIN_VALUE, Int.MIN_VALUE.toLong() - 1, 0L, Int.MAX_VALUE.toLong() + 1, Long.MAX_VALUE)
        repeat(300) {
            val tagInt = rng.nextInt(256)
            val tagLong = (tagInt + 1).coerceAtMost(255)
            val iv = edgeInts[rng.nextInt(edgeInts.size)]
            val lv = edgeLongs[rng.nextInt(edgeLongs.size)]
            val str = buildString {
                repeat(rng.nextInt(40)) {
                    append(if (rng.nextBoolean()) ('a' + rng.nextInt(26)) else ('一'.code + rng.nextInt(100)).toChar())
                }
            }
            val os = JceOutputStream(16)
            os.writeInt(iv, tagInt)
            if (tagLong > tagInt) os.writeLong(lv, tagLong)
            val wire = os.toByteArray()
            val input = JceInputStream(wire)
            assertEquals(iv, input.readInt(tagInt, true))
            if (tagLong > tagInt) assertEquals(lv, input.readLong(tagLong, true))

            val osStr = JceOutputStream(16)
            osStr.writeString(str, tagInt)
            assertEquals(str, JceInputStream(osStr.toByteArray()).readString(tagInt, true))
        }
    }

    private fun decodeInto(bytes: ByteArray, block: (JceInputStream) -> Unit) {
        block(JceInputStream(bytes))
    }
}
