package com.qq.taf.jce

import java.nio.ByteBuffer

/**
 * JCE 报文写入器。
 *
 * 每个字段写成「字段头 + 字段值」，字段头里的 tag 就是字段编号。
 * 值塞得进更小的类型就写更小的类型（int 塞得下写 short，short 塞得下写 byte），
 * 这是 JCE 线上格式的一部分，不能改。
 */
class JceOutputStream(capacity: Int = 128) {

    private var buffer: ByteBuffer = ByteBuffer.allocate(capacity.coerceAtLeast(16))

    fun toByteArray(): ByteArray {
        val out = ByteArray(buffer.position())
        System.arraycopy(buffer.array(), 0, out, 0, buffer.position())
        return out
    }

    // ---- 基础类型 ----

    fun writeByte(value: Byte, tag: Int) = writeLong(value.toLong(), tag)

    fun writeBoolean(value: Boolean, tag: Int) = writeLong(if (value) 1L else 0L, tag)

    fun writeShort(value: Short, tag: Int) = writeLong(value.toLong(), tag)

    fun writeInt(value: Int, tag: Int) = writeLong(value.toLong(), tag)

    fun writeLong(value: Long, tag: Int) {
        reserve(10)
        when (value) {
            0L -> writeHead(TYPE_ZERO, tag)
            in Byte.MIN_VALUE.toLong()..Byte.MAX_VALUE.toLong() -> {
                writeHead(TYPE_BYTE, tag)
                buffer.put(value.toByte())
            }
            in Short.MIN_VALUE.toLong()..Short.MAX_VALUE.toLong() -> {
                writeHead(TYPE_SHORT, tag)
                buffer.putShort(value.toShort())
            }
            in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() -> {
                writeHead(TYPE_INT, tag)
                buffer.putInt(value.toInt())
            }
            else -> {
                writeHead(TYPE_LONG, tag)
                buffer.putLong(value)
            }
        }
    }

    fun writeFloat(value: Float, tag: Int) {
        reserve(6)
        writeHead(TYPE_FLOAT, tag)
        buffer.putFloat(value)
    }

    fun writeDouble(value: Double, tag: Int) {
        reserve(10)
        writeHead(TYPE_DOUBLE, tag)
        buffer.putDouble(value)
    }

    fun writeString(value: String, tag: Int) {
        if (value.isEmpty()) {
            reserve(3)
            writeHead(TYPE_STRING1, tag)
            buffer.put(0)
            return
        }
        val bytes = value.toByteArray(Charsets.UTF_8)
        reserve(bytes.size + 10)
        if (bytes.size > 255) {
            writeHead(TYPE_STRING4, tag)
            buffer.putInt(bytes.size)
        } else {
            writeHead(TYPE_STRING1, tag)
            buffer.put(bytes.size.toByte())
        }
        buffer.put(bytes)
    }

    fun writeBytes(value: ByteArray, tag: Int) {
        reserve(value.size + 10)
        writeHead(TYPE_SIMPLE_LIST, tag)
        writeHead(TYPE_BYTE, 0)
        writeInt(value.size, 0)
        buffer.put(value)
    }

    fun writeStruct(value: JceWritable, tag: Int) {
        reserve(2)
        writeHead(TYPE_STRUCT_BEGIN, tag)
        value.writeTo(this)
        reserve(2)
        writeHead(TYPE_STRUCT_END, 0)
    }

    fun writeEmptyList(tag: Int) {
        reserve(3)
        writeHead(TYPE_LIST, tag)
        writeHead(TYPE_ZERO, 0)
    }

    fun writeStringList(value: List<String>, tag: Int) {
        reserve(8)
        writeHead(TYPE_LIST, tag)
        writeInt(value.size, 0)
        for (item in value) writeString(item, 0)
    }

    fun writeList(value: List<*>, tag: Int) {
        reserve(8)
        writeHead(TYPE_LIST, tag)
        writeInt(value.size, 0)
        for (item in value) writeValue(item, 0)
    }

    fun writeMap(value: Map<*, *>, tag: Int) {
        reserve(8)
        writeHead(TYPE_MAP, tag)
        writeInt(value.size, 0)
        for ((k, v) in value) {
            writeValue(k, 0)
            writeValue(v, 1)
        }
    }

    // ---- 内部 ----

    private fun writeValue(value: Any?, tag: Int) {
        when (value) {
            is Byte -> writeByte(value, tag)
            is Boolean -> writeBoolean(value, tag)
            is Short -> writeShort(value, tag)
            is Int -> writeInt(value, tag)
            is Long -> writeLong(value, tag)
            is Float -> writeFloat(value, tag)
            is Double -> writeDouble(value, tag)
            is String -> writeString(value, tag)
            is Map<*, *> -> writeMap(value, tag)
            is List<*> -> writeList(value, tag)
            is JceWritable -> writeStruct(value, tag)
            is ByteArray -> writeBytes(value, tag)
            else -> throw JceEncodeException("write object error: unsupport type. ${value?.javaClass}")
        }
    }

    private fun writeHead(type: Int, tag: Int) {
        if (tag < 0) throw JceEncodeException("tag is negative: $tag")
        if (tag < 15) {
            buffer.put((type or (tag shl 4)).toByte())
        } else if (tag < 256) {
            buffer.put((type or 240).toByte())
            buffer.put(tag.toByte())
        } else {
            throw JceEncodeException("tag is too large: $tag")
        }
    }

    private fun reserve(size: Int) {
        if (buffer.remaining() < size) {
            val needed = buffer.position().toLong() + size
            val grownSize = maxOf(needed, buffer.capacity().toLong() * 2L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
            if (grownSize < needed) throw JceEncodeException("buffer overflow: $needed")
            val grown = ByteBuffer.allocate(grownSize.toInt())
            grown.put(buffer.array(), 0, buffer.position())
            buffer = grown
        }
    }
}
