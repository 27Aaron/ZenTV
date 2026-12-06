package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 业务扩展字段。 */
class BusinessExtent : JceStruct() {
    var launchType: Int = 0

    override fun readFrom(input: JceInputStream) {
        launchType = input.readInt(0, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(launchType, 0)
    }
}
