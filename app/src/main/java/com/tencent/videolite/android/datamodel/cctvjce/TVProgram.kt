package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceReadable

/** 回看节目单里的一档节目（`TVTimeShiftProgram` 应答的列表元素），未用字段在流里原地跳过。 */
class TVProgram : JceReadable {
    var id: String? = ""
    var startTimestamp: Long = 0
    var name: String? = ""

    /** 该档节目允不允许回看 */
    var timeShiftFlag: Int = 0

    /** 时长（秒） */
    var duration: Int = 0
    var image: String? = ""

    override fun readFrom(input: JceInputStream) {
        id = input.readString(0, false)
        startTimestamp = input.readLong(1, false)
        name = input.readString(3, false)
        timeShiftFlag = input.readInt(5, false)
        duration = input.readInt(6, false)
        image = input.readString(9, false)
    }
}
