package com.qq.taf.jce

/**
 * 可从 JCE 报文读取的结构体：从结构体起始位置按 tag 逐个取字段。
 */
interface JceReadable {
    fun readFrom(input: JceInputStream)
}

/**
 * 可写入 JCE 报文的结构体：按 tag 顺序把字段依次写出去。
 */
interface JceWritable {
    fun writeTo(output: JceOutputStream)
}

/** 写入端别名，兼容只序列化请求体的既有调用方。 */
typealias JceStruct = JceWritable
