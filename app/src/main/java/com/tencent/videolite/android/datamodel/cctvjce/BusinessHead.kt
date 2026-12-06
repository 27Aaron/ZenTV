package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 报文头的业务部分。 */
class BusinessHead : JceStruct() {
    var type: Int = 0
    var head: ByteArray? = null

    override fun readFrom(input: JceInputStream) {
        type = input.readInt(0, true)
        head = input.readBytes(1, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(type, 0)
        head?.let { output.writeBytes(it, 1) }
    }
}
