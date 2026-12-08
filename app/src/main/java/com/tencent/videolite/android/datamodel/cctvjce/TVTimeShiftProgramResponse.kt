package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 回看节目单应答。 */
class TVTimeShiftProgramResponse : JceStruct() {
    var errcode: Int = 0
    var errmsg: String? = ""
    var programs: List<TVProgram> = emptyList()

    /** 频道级回看开关，1 = 这个频道支持回看 */
    var timeShiftFlag: Int = 0
    var currentServerTime: Long = 0
    var title: String? = ""

    override fun readFrom(input: JceInputStream) {
        // 服务端会把等于 0 的 errcode 省略掉，按可选读，缺了就是 0（成功）
        errcode = input.readInt(0, false)
        errmsg = input.readString(1, false)
        programs = input.readList(2, false) { s -> s.readStruct(0) { TVProgram() } } ?: emptyList()
        timeShiftFlag = input.readInt(3, false)
        currentServerTime = input.readLong(4, false)
        title = input.readString(5, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(errcode, 0)
        errmsg?.let { output.writeString(it, 1) }
        output.writeList(programs, 2)
        output.writeInt(timeShiftFlag, 3)
        output.writeLong(currentServerTime, 4)
        title?.let { output.writeString(it, 5) }
    }
}
