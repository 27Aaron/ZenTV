package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 安全校验信息。 */
class SafeInfo : JceStruct() {
    var type: Int = 0
    var safeKey: String? = ""
    var safeResult: ByteArray? = null

    override fun readFrom(input: JceInputStream) {
        type = input.readInt(0, false)
        safeKey = input.readString(1, false)
        safeResult = input.readBytes(2, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(type, 0)
        safeKey?.let { output.writeString(it, 1) }
        safeResult?.let { output.writeBytes(it, 2) }
    }
}
