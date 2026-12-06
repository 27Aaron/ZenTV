package com.qq.taf.jce

/**
 * JCE 结构体：一组按 tag 编号的字段。
 *
 * 读：从结构体起始位置按 tag 逐个取字段；写：按 tag 顺序把字段依次写出去。
 */
abstract class JceStruct {
    abstract fun readFrom(input: JceInputStream)

    abstract fun writeTo(output: JceOutputStream)
}
