package com.qq.taf.jce

/** 报文解包失败。 */
class JceDecodeException(message: String) : RuntimeException(message)

/** 报文打包失败。 */
class JceEncodeException(message: String) : RuntimeException(message)
