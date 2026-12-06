package com.qq.taf.jce

import java.nio.ByteBuffer
import java.nio.charset.Charset

/** 读一个字段的回调：字段类型和 tag 由调用方自己定。 */
fun interface JceFieldReader<T> {
    fun read(input: JceInputStream): T
}

/**
 * JCE 报文读取器。
 *
 * 报文是一串「字段头 + 字段值」，字段头里的 tag 就是字段编号。
 * 结构体内部按 tag 递增排列，所以读第 N 个字段之前要先跳过前面的。
 *
 * 报文来自网络，按不可信的数据对待：长度、嵌套深度、剩余字节数都对得上才往下读，
 * 对不上抛 [JceDecodeException]。不会照着报文里报的长度去分配内存。
 */
class JceInputStream private constructor(private var buffer: ByteBuffer) {

    constructor(bytes: ByteArray) : this(ByteBuffer.wrap(bytes))

    /** 字符串编码，默认 UTF-8（央视频的接口用的就是它）。 */
    var serverEncoding: String = "UTF-8"
        set(value) {
            field = value
            charset = try {
                Charset.forName(value)
            } catch (e: IllegalArgumentException) {
                Charsets.UTF_8
            }
        }

    private var charset: Charset = Charsets.UTF_8

    /** 跳字段的时候已经套了几层结构体，见 [skipField] */
    private var depth = 0

    // ---- 基础类型 ----

    fun readInt(tag: Int, required: Boolean): Int {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return 0
        }
        return when (val type = readHead().type) {
            TYPE_BYTE -> i8()
            TYPE_SHORT -> i16()
            TYPE_INT -> i32()
            TYPE_ZERO -> 0
            else -> throw mismatch(type)
        }
    }

    fun readLong(tag: Int, required: Boolean): Long {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return 0L
        }
        return when (val type = readHead().type) {
            TYPE_BYTE -> i8().toLong()
            TYPE_SHORT -> i16().toLong()
            TYPE_INT -> i32().toLong()
            TYPE_LONG -> i64()
            TYPE_ZERO -> 0L
            else -> throw mismatch(type)
        }
    }

    fun readByte(tag: Int, required: Boolean): Byte {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return 0
        }
        return when (val type = readHead().type) {
            TYPE_BYTE -> i8().toByte()
            TYPE_ZERO -> 0
            else -> throw mismatch(type)
        }
    }

    fun readBoolean(tag: Int, required: Boolean): Boolean {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return false
        }
        return when (val type = readHead().type) {
            TYPE_BYTE -> i8() != 0
            TYPE_ZERO -> false
            else -> throw mismatch(type)
        }
    }

    fun readFloat(tag: Int, required: Boolean): Float {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return 0f
        }
        return when (val type = readHead().type) {
            TYPE_FLOAT -> f32()
            TYPE_ZERO -> 0f
            else -> throw mismatch(type)
        }
    }

    fun readDouble(tag: Int, required: Boolean): Double {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return 0.0
        }
        return when (val type = readHead().type) {
            TYPE_FLOAT -> f32().toDouble()
            TYPE_DOUBLE -> f64()
            TYPE_ZERO -> 0.0
            else -> throw mismatch(type)
        }
    }

    fun readString(tag: Int, required: Boolean): String? {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return null
        }
        return when (val type = readHead().type) {
            TYPE_STRING1 -> String(readRaw(i8() and 0xFF), charset)
            TYPE_STRING4 -> String(readRaw(checkSize(i32())), charset)
            else -> throw mismatch(type)
        }
    }

    fun readBytes(tag: Int, required: Boolean): ByteArray? {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return null
        }
        return when (val type = readHead().type) {
            TYPE_LIST -> {
                // 每个字节各带一个字段头
                val size = checkSize(readInt(0, true))
                ByteArray(size) { readByte(0, true) }
            }
            TYPE_SIMPLE_LIST -> {
                val head = readHead()
                if (head.type != TYPE_BYTE) throw mismatch(head.type)
                readRaw(checkSize(readInt(0, true)))
            }
            else -> throw mismatch(type)
        }
    }

    /** 读一个必有的子结构体，[factory] 用来造一个空实例往里填。 */
    fun <T : JceStruct> readStruct(tag: Int, factory: () -> T): T {
        if (!skipToTag(tag)) throw JceDecodeException("require field not exist: tag $tag")
        val head = readHead()
        if (head.type != TYPE_STRUCT_BEGIN) throw mismatch(head.type)
        val value = factory()
        value.readFrom(this)
        skipToStructEnd()
        return value
    }

    /** 读一个可选的子结构体，字段不存在返回 null。 */
    fun <T : JceStruct> readStructOrNull(tag: Int, factory: () -> T): T? {
        if (!skipToTag(tag)) return null
        val head = readHead()
        if (head.type != TYPE_STRUCT_BEGIN) throw mismatch(head.type)
        val value = factory()
        value.readFrom(this)
        skipToStructEnd()
        return value
    }

    /** 读一个列表，元素按 [element] 的定义逐个读。 */
    fun <T> readList(tag: Int, required: Boolean, element: JceFieldReader<T>): List<T>? {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return null
        }
        val head = readHead()
        if (head.type != TYPE_LIST) throw mismatch(head.type)
        val size = checkSize(readInt(0, true))
        // 报文里的长度只用来循环，不拿来定容量：坏报文报个几百万，照着分配就把内存吃光了
        val result = ArrayList<T>(minOf(size, CAPACITY_HINT))
        repeat(size) { result.add(element.read(this)) }
        return result
    }

    /** 读一个字典，键在 tag 0、值在 tag 1。 */
    fun <K, V> readMap(
        tag: Int,
        required: Boolean,
        key: JceFieldReader<K>,
        value: JceFieldReader<V>,
    ): Map<K, V> {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist: tag $tag")
            return emptyMap()
        }
        val head = readHead()
        if (head.type != TYPE_MAP) throw mismatch(head.type)
        val size = checkSize(readInt(0, true))
        val result = LinkedHashMap<K, V>(minOf(size, CAPACITY_HINT))
        repeat(size) {
            val k = key.read(this)
            val v = value.read(this)
            result[k] = v
        }
        return result
    }

    // ---- 内部 ----

    /**
     * 集合和字符串的长度只能落在 0 到剩余字节数之间：内容至少每个元素占一个字节，
     * 比剩余字节还多的长度一定是坏报文。
     */
    private fun checkSize(size: Int): Int {
        if (size < 0 || size > buffer.remaining()) throw JceDecodeException("size invalid: $size")
        return size
    }

    private fun mismatch(type: Int): JceDecodeException =
        JceDecodeException("type mismatch: $type")

    /** 接下来要读 [count] 个字节，不够就是报文不完整 */
    private fun need(count: Int) {
        if (buffer.remaining() < count) throw JceDecodeException("数据不完整：还差 $count 个字节")
    }

    private fun i8(): Int {
        need(1)
        return buffer.get().toInt()
    }

    private fun i16(): Int {
        need(2)
        return buffer.short.toInt()
    }

    private fun i32(): Int {
        need(4)
        return buffer.int
    }

    private fun i64(): Long {
        need(8)
        return buffer.long
    }

    private fun f32(): Float {
        need(4)
        return buffer.float
    }

    private fun f64(): Double {
        need(8)
        return buffer.double
    }

    private class Head(val type: Int, val tag: Int, val size: Int)

    private fun readHead(): Head {
        val b = i8()
        val type = b and 15
        val tag = (b and 240) shr 4
        if (tag != 15) return Head(type, tag, 1)
        return Head(type, i8() and 255, 2)
    }

    /**
     * 看一眼下一个字段头，位置不动。
     * 一个完整的字段头都读不出来就是数据到头了，返回 null。
     */
    private fun peekHead(): Head? {
        val dup = buffer.duplicate()
        if (!dup.hasRemaining()) return null
        val b = dup.get().toInt()
        val type = b and 15
        val tag = (b and 240) shr 4
        if (tag != 15) return Head(type, tag, 1)
        if (!dup.hasRemaining()) return null
        return Head(type, dup.get().toInt() and 255, 2)
    }

    /**
     * 跳到 tag 指定的字段；字段不存在返回 false。
     *
     * 数据到头了算「不存在」：最外层的结构体是不带结束标记的，后面没有字段了就是到头了。
     * 但要是跳到一半发现某个字段的长度跟数据对不上，那是报文坏了，照常抛异常。
     */
    private fun skipToTag(tag: Int): Boolean {
        var head = peekHead() ?: return false
        while (tag > head.tag && head.type != TYPE_STRUCT_END) {
            buffer.position(buffer.position() + head.size)
            skipField(head.type)
            head = peekHead() ?: return false
        }
        return head.type != TYPE_STRUCT_END && tag == head.tag
    }

    private fun skipToStructEnd() {
        while (true) {
            val head = readHead()
            if (head.type == TYPE_STRUCT_END) return
            skipField(head.type)
        }
    }

    /** 跳过当前字段的值（字段头已经读掉了）。 */
    private fun skipField(type: Int) {
        when (type) {
            TYPE_BYTE -> skip(1)
            TYPE_SHORT -> skip(2)
            TYPE_INT -> skip(4)
            TYPE_LONG -> skip(8)
            TYPE_FLOAT -> skip(4)
            TYPE_DOUBLE -> skip(8)
            TYPE_STRING1 -> skip(checkSize(i8() and 0xFF))
            TYPE_STRING4 -> skip(checkSize(i32()))
            TYPE_MAP -> repeat(checkSize(readInt(0, true))) {
                skipFieldHead()
                skipFieldHead()
            }
            TYPE_LIST -> repeat(checkSize(readInt(0, true))) { skipFieldHead() }
            TYPE_STRUCT_BEGIN -> {
                // 嵌套深度是跟着数据走的。不给上限的话，一段全是「结构体开始」的报文就能把栈打穿
                if (++depth > MAX_DEPTH) throw JceDecodeException("嵌套超过 $MAX_DEPTH 层")
                try {
                    skipToStructEnd()
                } finally {
                    depth--
                }
            }
            TYPE_STRUCT_END, TYPE_ZERO -> Unit
            TYPE_SIMPLE_LIST -> {
                val head = readHead()
                if (head.type != TYPE_BYTE) throw mismatch(head.type)
                skip(checkSize(readInt(0, true)))
            }
            else -> throw JceDecodeException("invalid type: $type")
        }
    }

    private fun skipFieldHead() {
        skipField(readHead().type)
    }

    private fun skip(count: Int) {
        buffer.position(buffer.position() + count)
    }

    private fun readRaw(size: Int): ByteArray {
        need(size)
        val bytes = ByteArray(size)
        buffer.get(bytes)
        return bytes
    }
}
