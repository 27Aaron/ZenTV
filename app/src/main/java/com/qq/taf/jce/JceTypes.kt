package com.qq.taf.jce

/** 字段类型，编码在字段头的低 4 位里。 */
internal const val TYPE_BYTE = 0
internal const val TYPE_SHORT = 1
internal const val TYPE_INT = 2
internal const val TYPE_LONG = 3
internal const val TYPE_FLOAT = 4
internal const val TYPE_DOUBLE = 5
internal const val TYPE_STRING1 = 6
internal const val TYPE_STRING4 = 7
internal const val TYPE_MAP = 8
internal const val TYPE_LIST = 9
internal const val TYPE_STRUCT_BEGIN = 10
internal const val TYPE_STRUCT_END = 11
internal const val TYPE_ZERO = 12
internal const val TYPE_SIMPLE_LIST = 13

/** 跳字段时允许的结构体嵌套层数，超过了当成坏报文。这套接口最深也就嵌套三四层。 */
internal const val MAX_DEPTH = 64

/** 按报文里的长度建列表时先只给这么多容量，不够了让它自己长。 */
internal const val CAPACITY_HINT = 64
