package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 账号信息。 */
class ExtentAccount : JceStruct() {
    var type: Int = 0
    var accountId: String? = ""

    override fun readFrom(input: JceInputStream) {
        type = input.readInt(0, true)
        accountId = input.readString(1, true)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(type, 0)
        accountId?.let { output.writeString(it, 1) }
    }
}
