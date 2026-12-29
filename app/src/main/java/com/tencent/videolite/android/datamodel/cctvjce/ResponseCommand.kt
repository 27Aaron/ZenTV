package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceReadable

/** 应答报文。 */
class ResponseCommand : JceReadable {
    var head: ResponseHead? = null
    var body: ByteArray? = null

    override fun readFrom(input: JceInputStream) {
        head = input.readStructOrNull(0) { ResponseHead() }
        body = input.readBytes(1, false)
    }
}
