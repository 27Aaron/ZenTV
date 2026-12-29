package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceWritable

/** 请求头（不用登录，tag 5/7 始终写空列表，tag 9/10 恒为 0；未用到的可选子结构体 6/11/12 省略）。 */
class RequestHead : JceWritable {
    var requestId: Int = 0
    var cmdId: Int = 0
    var qua: QUA? = null
    var appId: String? = ""
    var guid: String? = ""
    var oemPlatform: Int = 0

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(requestId, 0)
        output.writeInt(cmdId, 1)
        qua?.let { output.writeStruct(it, 2) }
        appId?.let { output.writeString(it, 3) }
        guid?.let { output.writeString(it, 4) }
        output.writeEmptyList(5)
        output.writeEmptyList(7)
        output.writeInt(oemPlatform, 8)
        output.writeInt(0, 9)
        output.writeInt(0, 10)
    }
}
