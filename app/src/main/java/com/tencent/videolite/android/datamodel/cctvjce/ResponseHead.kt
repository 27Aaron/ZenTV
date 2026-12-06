package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 应答头。 */
class ResponseHead : JceStruct() {
    var requestId: Int = 0
    var cmdId: Int = 0
    var errCode: Int = 0
    var sUserid: String? = ""

    override fun readFrom(input: JceInputStream) {
        requestId = input.readInt(0, true)
        cmdId = input.readInt(1, true)
        errCode = input.readInt(2, true)
        sUserid = input.readString(3, true)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(requestId, 0)
        output.writeInt(cmdId, 1)
        output.writeInt(errCode, 2)
        sUserid?.let { output.writeString(it, 3) }
    }
}
