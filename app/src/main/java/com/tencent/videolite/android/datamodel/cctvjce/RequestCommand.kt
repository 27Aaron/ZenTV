package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceWritable

/** 请求报文。 */
class RequestCommand : JceWritable {
    var head: RequestHead = RequestHead()
    var body: ByteArray? = null

    override fun writeTo(output: JceOutputStream) {
        output.writeStruct(head, 0)
        body?.let { output.writeBytes(it, 1) }
    }
}
