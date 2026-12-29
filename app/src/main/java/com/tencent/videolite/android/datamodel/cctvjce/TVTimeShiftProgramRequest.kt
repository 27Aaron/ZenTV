package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceWritable

/** 回看节目单请求（cmdId 24897）。服务端只见识过只填 [pid] 的用法，type/day 留空。 */
class TVTimeShiftProgramRequest : JceWritable {
    var pid: String? = ""

    override fun writeTo(output: JceOutputStream) {
        pid?.let { output.writeString(it, 0) }
        output.writeString("", 1)
        output.writeString("", 2)
    }
}
