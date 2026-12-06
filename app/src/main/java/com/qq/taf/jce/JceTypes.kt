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

/** 字符串长度上限，超过了当成坏报文。 */
internal const val MAX_STRING_LENGTH = 104857600
