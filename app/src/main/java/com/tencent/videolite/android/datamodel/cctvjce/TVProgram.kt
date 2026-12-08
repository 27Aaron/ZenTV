package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 回看节目单里的一档节目（`TVTimeShiftProgram` 应答的列表元素）。 */
class TVProgram : JceStruct() {
    var id: String? = ""
    var startTimestamp: Long = 0

    /** 服务端给的播出时间字符串（展示用，客户端不算时间） */
    var epgTime: String? = ""
    var name: String? = ""

    /** 版权位，非 0 的档位回看可能被服务端拒 */
    var copyRight: Int = 0

    /** 该档节目允不允许回看 */
    var timeShiftFlag: Int = 0

    /** 时长（秒） */
    var duration: Int = 0
    var picScreenFlag: Int = 0
    var videoScreenFlag: Int = 0
    var image: String? = ""

    override fun readFrom(input: JceInputStream) {
        id = input.readString(0, false)
        startTimestamp = input.readLong(1, false)
        epgTime = input.readString(2, false)
        name = input.readString(3, false)
        copyRight = input.readInt(4, false)
        timeShiftFlag = input.readInt(5, false)
        duration = input.readInt(6, false)
        picScreenFlag = input.readInt(7, false)
        videoScreenFlag = input.readInt(8, false)
        image = input.readString(9, false)
    }

    override fun writeTo(output: JceOutputStream) {
        id?.let { output.writeString(it, 0) }
        output.writeLong(startTimestamp, 1)
        epgTime?.let { output.writeString(it, 2) }
        name?.let { output.writeString(it, 3) }
        output.writeInt(copyRight, 4)
        output.writeInt(timeShiftFlag, 5)
        output.writeInt(duration, 6)
        output.writeInt(picScreenFlag, 7)
        output.writeInt(videoScreenFlag, 8)
        image?.let { output.writeString(it, 9) }
    }
}
