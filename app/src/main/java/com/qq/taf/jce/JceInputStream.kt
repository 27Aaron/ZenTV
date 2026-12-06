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
 */
class JceInputStream private constructor(private var buffer: ByteBuffer) {

    constructor(bytes: ByteArray) : this(ByteBuffer.wrap(bytes))

    /** 字符串编码，默认 GBK。 */
    var serverEncoding: String = "GBK"
        set(value) {
            field = value
            charset = try {
                Charset.forName(value)
            } catch (e: IllegalArgumentException) {
                Charsets.UTF_8
            }
        }

    private var charset: Charset = Charset.forName("GBK")

    // ---- 基础类型 ----

    fun readInt(tag: Int, required: Boolean): Int {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist.")
            return 0
        }
        return when (readHead().type) {
            TYPE_BYTE -> buffer.get().toInt()
            TYPE_SHORT -> buffer.short.toInt()
            TYPE_INT -> buffer.int
            TYPE_ZERO -> 0
            else -> throw JceDecodeException("type mismatch.")
        }
    }

    fun readLong(tag: Int, required: Boolean): Long {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist.")
            return 0L
        }
        return when (readHead().type) {
            TYPE_BYTE -> buffer.get().toInt().toLong()
            TYPE_SHORT -> buffer.short.toInt().toLong()
            TYPE_INT -> buffer.int.toLong()
            TYPE_LONG -> buffer.long
            TYPE_ZERO -> 0L
            else -> throw JceDecodeException("type mismatch.")
        }
    }

    fun readByte(tag: Int, required: Boolean): Byte {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist.")
            return 0
        }
        return when (readHead().type) {
            TYPE_BYTE -> buffer.get()
            TYPE_ZERO -> 0
            else -> throw JceDecodeException("type mismatch.")
        }
    }

    fun readBoolean(tag: Int, required: Boolean): Boolean {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist.")
            return false
        }
        return when (readHead().type) {
            TYPE_BYTE -> buffer.get().toInt() != 0
            TYPE_ZERO -> false
            else -> throw JceDecodeException("type mismatch.")
        }
    }

    fun readFloat(tag: Int, required: Boolean): Float {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist.")
            return 0f
        }
        return when (readHead().type) {
            TYPE_FLOAT -> buffer.float
            TYPE_ZERO -> 0f
            else -> throw JceDecodeException("type mismatch.")
        }
    }

    fun readDouble(tag: Int, required: Boolean): Double {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist.")
            return 0.0
        }
        return when (readHead().type) {
            TYPE_FLOAT -> buffer.float.toDouble()
            TYPE_DOUBLE -> buffer.double
            TYPE_ZERO -> 0.0
            else -> throw JceDecodeException("type mismatch.")
        }
    }

    fun readString(tag: Int, required: Boolean): String? {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist.")
            return null
        }
        return when (readHead().type) {
            TYPE_STRING1 -> {
                val size = buffer.get().toInt() and 0xFF
                String(readRaw(size), charset)
            }
            TYPE_STRING4 -> {
                val size = buffer.int
                if (size < 0 || size > MAX_STRING_LENGTH || size > buffer.capacity()) {
                    throw JceDecodeException("String too long: $size")
                }
                String(readRaw(size), charset)
            }
            else -> throw JceDecodeException("type mismatch.")
        }
    }

    fun readBytes(tag: Int, required: Boolean): ByteArray? {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist.")
            return null
        }
        return when (readHead().type) {
            TYPE_LIST -> {
                val size = readInt(0, true)
                if (size < 0 || size > buffer.capacity()) {
                    throw JceDecodeException("size invalid: $size")
                }
                ByteArray(size) { readByte(0, true) }
            }
            TYPE_SIMPLE_LIST -> {
                val head = readHead()
                if (head.type != TYPE_BYTE) throw JceDecodeException("type mismatch.")
                val size = readInt(0, true)
                if (size < 0 || size > buffer.capacity()) {
                    throw JceDecodeException("invalid size: $size")
                }
                readRaw(size)
            }
            else -> throw JceDecodeException("type mismatch.")
        }
    }

    /** 读一个必有的子结构体，[factory] 用来造一个空实例往里填。 */
    fun <T : JceStruct> readStruct(tag: Int, factory: () -> T): T {
        if (!skipToTag(tag)) throw JceDecodeException("require field not exist.")
        val head = readHead()
        if (head.type != TYPE_STRUCT_BEGIN) throw JceDecodeException("type mismatch.")
        val value = factory()
        value.readFrom(this)
        skipToStructEnd()
        return value
    }

    /** 读一个可选的子结构体，字段不存在返回 null。 */
    fun <T : JceStruct> readStructOrNull(tag: Int, factory: () -> T): T? {
        if (!skipToTag(tag)) return null
        val head = readHead()
        if (head.type != TYPE_STRUCT_BEGIN) throw JceDecodeException("type mismatch.")
        val value = factory()
        value.readFrom(this)
        skipToStructEnd()
        return value
    }

    /** 读一个列表，元素按 [element] 的定义逐个读。 */
    fun <T> readList(tag: Int, required: Boolean, element: JceFieldReader<T>): List<T>? {
        if (!skipToTag(tag)) {
            if (required) throw JceDecodeException("require field not exist.")
            return null
        }
        val head = readHead()
        if (head.type != TYPE_LIST) throw JceDecodeException("type mismatch.")
        val size = readInt(0, true)
        if (size < 0) throw JceDecodeException("size invalid: $size")
        val result = ArrayList<T>(size)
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
            if (required) throw JceDecodeException("require field not exist.")
            return emptyMap()
        }
        val head = readHead()
        if (head.type != TYPE_MAP) throw JceDecodeException("type mismatch.")
        val size = readInt(0, true)
        if (size < 0) throw JceDecodeException("size invalid: $size")
        val result = LinkedHashMap<K, V>()
        repeat(size) {
            val k = key.read(this)
            val v = value.read(this)
            result[k] = v
        }
        return result
    }

    // ---- 内部 ----

    private class Head(val type: Int, val tag: Int, val size: Int)

    private fun readHead(): Head {
        val b = buffer.get().toInt()
        val type = b and 15
        val tag = (b and 240) shr 4
        if (tag != 15) return Head(type, tag, 1)
        return Head(type, buffer.get().toInt() and 255, 2)
    }

    private fun peekHead(): Head {
        val dup = buffer.duplicate()
        val b = dup.get().toInt()
        val type = b and 15
        val tag = (b and 240) shr 4
        if (tag != 15) return Head(type, tag, 1)
        return Head(type, dup.get().toInt() and 255, 2)
    }

    /** 跳到 tag 指定的字段；字段不存在返回 false。 */
    private fun skipToTag(tag: Int): Boolean {
        try {
            var head = peekHead()
            while (tag > head.tag && head.type != TYPE_STRUCT_END) {
                buffer.position(buffer.position() + head.size)
                skipField(head.type)
                head = peekHead()
            }
            return head.type != TYPE_STRUCT_END && tag == head.tag
        } catch (e: RuntimeException) {
            return false
        }
    }

    /** 跳到本结构体的结束标记。 */
    private fun skipToStructEnd() {
        while (true) {
            val head = readHead()
            skipField(head.type)
            if (head.type == TYPE_STRUCT_END) return
        }
    }

    /** 跳过当前字段的值。 */
    private fun skipField(type: Int) {
        when (type) {
            TYPE_BYTE -> skip(1)
            TYPE_SHORT -> skip(2)
            TYPE_INT -> skip(4)
            TYPE_LONG -> skip(8)
            TYPE_FLOAT -> skip(4)
            TYPE_DOUBLE -> skip(8)
            TYPE_STRING1 -> skip(buffer.get().toInt() and 0xFF)
            TYPE_STRING4 -> skip(buffer.int)
            TYPE_MAP -> repeat(readInt(0, true) * 2) { skipFieldHead() }
            TYPE_LIST -> repeat(readInt(0, true)) { skipFieldHead() }
            TYPE_STRUCT_BEGIN -> skipToStructEnd()
            TYPE_STRUCT_END, TYPE_ZERO -> Unit
            TYPE_SIMPLE_LIST -> {
                val head = readHead()
                if (head.type != TYPE_BYTE) {
                    throw JceDecodeException("skipField with invalid type: $type, ${head.type}")
                }
                skip(readInt(0, true))
            }
            else -> throw JceDecodeException("invalid type.")
        }
    }

    private fun skipFieldHead() {
        val head = readHead()
        skipField(head.type)
    }

    private fun skip(count: Int) {
        buffer.position(buffer.position() + count)
    }

    private fun readRaw(size: Int): ByteArray {
        val bytes = ByteArray(size)
        buffer.get(bytes)
        return bytes
    }
}
