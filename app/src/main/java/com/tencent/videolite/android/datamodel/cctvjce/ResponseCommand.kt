package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 应答报文。 */
class ResponseCommand : JceStruct() {
    var head: ResponseHead? = null
    var body: ByteArray? = null
    var businessHead: BusinessHead? = null

    override fun readFrom(input: JceInputStream) {
        head = input.readStructOrNull(0) { ResponseHead() }
        body = input.readBytes(1, false)
        businessHead = input.readStructOrNull(2) { BusinessHead() }
    }

    override fun writeTo(output: JceOutputStream) {
        head?.let { output.writeStruct(it, 0) }
        body?.let { output.writeBytes(it, 1) }
        businessHead?.let { output.writeStruct(it, 2) }
    }
}
