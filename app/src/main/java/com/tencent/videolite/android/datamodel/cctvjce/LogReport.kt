package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 上报用的日志信息。 */
class LogReport : JceStruct() {
    var pageId: String? = ""
    var refPageId: String? = ""
    var pageStep: Int = 0
    var callType: String? = ""
    var isAuto: Int = 0
    var vid: String? = ""
    var pid: String? = ""
    var from: String? = ""
    var channelId: String? = ""
    var mid: String? = ""
    var extent: String? = ""

    override fun readFrom(input: JceInputStream) {
        pageId = input.readString(0, false)
        refPageId = input.readString(1, false)
        pageStep = input.readInt(2, false)
        callType = input.readString(3, false)
        isAuto = input.readInt(4, false)
        vid = input.readString(5, false)
        pid = input.readString(6, false)
        from = input.readString(7, false)
        channelId = input.readString(8, false)
        mid = input.readString(9, false)
        extent = input.readString(10, false)
    }

    override fun writeTo(output: JceOutputStream) {
        pageId?.let { output.writeString(it, 0) }
        refPageId?.let { output.writeString(it, 1) }
        output.writeInt(pageStep, 2)
        callType?.let { output.writeString(it, 3) }
        output.writeInt(isAuto, 4)
        vid?.let { output.writeString(it, 5) }
        pid?.let { output.writeString(it, 6) }
        from?.let { output.writeString(it, 7) }
        channelId?.let { output.writeString(it, 8) }
        mid?.let { output.writeString(it, 9) }
        extent?.let { output.writeString(it, 10) }
    }
}
