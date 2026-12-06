package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 节目单请求：一次问多个频道。 */
class TVProgramRecentListRequest : JceStruct() {
    var tvpids: List<String>? = null

    override fun readFrom(input: JceInputStream) {
        tvpids = input.readList(0, false) { it.readString(0, true) ?: "" }
    }

    override fun writeTo(output: JceOutputStream) {
        tvpids?.let { output.writeList(it, 0) }
    }
}
