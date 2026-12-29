package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceReadable

/** 节目单应答：频道 pid → 该频道的节目列表。 */
class TVProgramRecentListResponse : JceReadable {
    var errCode: Int = 0
    var errMsg: String? = ""
    var programInfos: Map<String, List<TVProgramInfo>> = emptyMap()
    var intervalSec: Long = 0

    override fun readFrom(input: JceInputStream) {
        errCode = input.readInt(0, true)
        errMsg = input.readString(1, false)
        programInfos = input.readMap(
            2, false,
            { it.readString(0, true) ?: "" },
            { it.readList(1, true) { s -> s.readStruct(0) { TVProgramInfo() } } ?: emptyList() },
        )
        intervalSec = input.readLong(3, false)
    }
}
