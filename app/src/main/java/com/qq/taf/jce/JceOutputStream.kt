package com.qq.taf.jce

import java.nio.ByteBuffer
import java.nio.charset.Charset

/**
 * JCE 报文写入器。
 *
 * 每个字段写成「字段头 + 字段值」，字段头里的 tag 就是字段编号。
 * 值能塞进更小的类型时就用更小的类型（int 塞得下就写成 short，short 塞得下就写成 byte），
 * 这是 JCE 线上格式的一部分，不能改。
 */
class JceOutputStream(capacity: Int = 128) {

    private var buffer: ByteBuffer = ByteBuffer.allocate(capacity)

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

    fun toByteArray(): ByteArray {
        val out = ByteArray(buffer.position())
        System.arraycopy(buffer.array(), 0, out, 0, buffer.position())
        return out
    }

    // ---- 基础类型 ----

    fun writeByte(value: Byte, tag: Int) {
        reserve(3)
        if (value == 0.toByte()) {
            writeHead(TYPE_ZERO, tag)
        } else {
            writeHead(TYPE_BYTE, tag)
            buffer.put(value)
        }
    }

    fun writeBoolean(value: Boolean, tag: Int) = writeByte(if (value) 1 else 0, tag)

    fun writeShort(value: Short, tag: Int) {
        reserve(4)
        if (value in -128..127) {
            writeByte(value.toByte(), tag)
        } else {
            writeHead(TYPE_SHORT, tag)
            buffer.putShort(value)
        }
    }

    fun writeInt(value: Int, tag: Int) {
        reserve(6)
        if (value in -32768..32767) {
            writeShort(value.toShort(), tag)
        } else {
            writeHead(TYPE_INT, tag)
            buffer.putInt(value)
        }
    }

    fun writeLong(value: Long, tag: Int) {
        reserve(10)
        if (value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            writeInt(value.toInt(), tag)
        } else {
            writeHead(TYPE_LONG, tag)
            buffer.putLong(value)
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
        val bytes = value.toByteArray(charset)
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
        reserve(value.size + 8)
        writeHead(TYPE_SIMPLE_LIST, tag)
        writeHead(TYPE_BYTE, 0)
        writeInt(value.size, 0)
        buffer.put(value)
    }

    fun writeStruct(value: JceStruct, tag: Int) {
        reserve(2)
        writeHead(TYPE_STRUCT_BEGIN, tag)
        value.writeTo(this)
        reserve(2)
        writeHead(TYPE_STRUCT_END, 0)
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
            is JceStruct -> writeStruct(value, tag)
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
            val grown = ByteBuffer.allocate((buffer.capacity() + size) * 2)
            grown.put(buffer.array(), 0, buffer.position())
            buffer = grown
        }
    }
}
