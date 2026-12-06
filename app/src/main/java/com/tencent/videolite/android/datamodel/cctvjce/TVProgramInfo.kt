package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 一档节目（只解出展示所需的标题、开始时间和时长，其余字段在流里原地跳过）。 */
class TVProgramInfo : JceStruct() {
    var title: String? = ""
    var startTimestamp: Long = 0
    var duration: Long = 0
    var programTitle: String? = ""

    override fun readFrom(input: JceInputStream) {
        title = input.readString(1, false)
        startTimestamp = input.readLong(2, false)
        duration = input.readLong(4, false)
        programTitle = input.readString(6, false)
    }

    override fun writeTo(output: JceOutputStream) {
        title?.let { output.writeString(it, 1) }
        output.writeLong(startTimestamp, 2)
        output.writeLong(duration, 4)
        programTitle?.let { output.writeString(it, 6) }
    }
}
