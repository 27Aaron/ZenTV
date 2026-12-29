package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceWritable

/** 节目单请求：一次问多个频道。 */
class TVProgramRecentListRequest : JceWritable {
    var tvpids: List<String>? = null

    override fun writeTo(output: JceOutputStream) {
        tvpids?.let { output.writeStringList(it, 0) }
    }
}
