package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 回看节目单请求（cmdId 24897）。服务端只见识过只填 [pid] 的用法，type/day 留空。 */
class TVTimeShiftProgramRequest : JceStruct() {
    var pid: String? = ""
    var type: String? = ""
    var day: String? = ""

    override fun readFrom(input: JceInputStream) {
        pid = input.readString(0, true)
        type = input.readString(1, false)
        day = input.readString(2, false)
    }

    override fun writeTo(output: JceOutputStream) {
        pid?.let { output.writeString(it, 0) }
        type?.let { output.writeString(it, 1) }
        day?.let { output.writeString(it, 2) }
    }
}
