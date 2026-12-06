package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 请求报文。 */
class RequestCommand : JceStruct() {
    var head: RequestHead = RequestHead()
    var body: ByteArray? = null

    override fun readFrom(input: JceInputStream) {
        head = input.readStruct(0) { RequestHead() }
        body = input.readBytes(1, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeStruct(head, 0)
        body?.let { output.writeBytes(it, 1) }
    }
}
