package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 一档节目。 */
class TVProgramInfo : JceStruct() {
    var imageUrl: String? = ""
    var title: String? = ""
    var startTimestamp: Long = 0
    var imageType: Int = 0
    var duration: Long = 0
    var timestamp: Long = 0
    var programTitle: String? = ""

    override fun readFrom(input: JceInputStream) {
        imageUrl = input.readString(0, false)
        title = input.readString(1, false)
        startTimestamp = input.readLong(2, false)
        imageType = input.readInt(3, false)
        duration = input.readLong(4, false)
        timestamp = input.readLong(5, false)
        programTitle = input.readString(6, false)
    }

    override fun writeTo(output: JceOutputStream) {
        imageUrl?.let { output.writeString(it, 0) }
        title?.let { output.writeString(it, 1) }
        output.writeLong(startTimestamp, 2)
        output.writeInt(imageType, 3)
        output.writeLong(duration, 4)
        output.writeLong(timestamp, 5)
        programTitle?.let { output.writeString(it, 6) }
    }
}
