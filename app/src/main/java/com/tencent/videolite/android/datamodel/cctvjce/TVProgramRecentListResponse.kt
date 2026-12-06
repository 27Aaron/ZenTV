package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceFieldReader
import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 节目单应答：频道 pid → 该频道的节目列表。 */
class TVProgramRecentListResponse : JceStruct() {
    var errCode: Int = 0
    var errMsg: String? = ""
    var programInfos: Map<String, List<TVProgramInfo>> = emptyMap()
    var intervalSec: Long = 0

    override fun readFrom(input: JceInputStream) {
        errCode = input.readInt(0, true)
        errMsg = input.readString(1, false)
        programInfos = input.readMap(
            2, false,
            JceFieldReader { it.readString(0, true) ?: "" },
            JceFieldReader { it.readList(1, true) { s -> s.readStruct(0) { TVProgramInfo() } } ?: emptyList() },
        )
        intervalSec = input.readLong(3, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(errCode, 0)
        errMsg?.let { output.writeString(it, 1) }
        output.writeMap(programInfos, 2)
        output.writeLong(intervalSec, 3)
    }
}
