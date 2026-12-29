package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceReadable

/** 一档节目：封面/实时快照地址、标题、开始时间、时长，其余字段在流里原地跳过。 */
class TVProgramInfo : JceReadable {
    var imageUrl: String? = ""
    var title: String? = ""
    var startTimestamp: Long = 0
    var duration: Long = 0
    var programTitle: String? = ""

    override fun readFrom(input: JceInputStream) {
        imageUrl = input.readString(0, false)
        title = input.readString(1, false)
        startTimestamp = input.readLong(2, false)
        duration = input.readLong(4, false)
        programTitle = input.readString(6, false)
    }
}
