package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 请求头（不用登录，tag 5/7 始终写空列表；未用到的可选子结构体 6/11/12 省略）。 */
class RequestHead : JceStruct() {
    var requestId: Int = 0
    var cmdId: Int = 0
    var qua: QUA? = null
    var appId: String? = ""
    var guid: String? = ""
    var oemPlatform: Int = 0
    var isSupportDolby: Int = 0
    var contentType: Int = 0

    override fun readFrom(input: JceInputStream) {
        requestId = input.readInt(0, true)
        cmdId = input.readInt(1, true)
        qua = input.readStructOrNull(2) { QUA() }
        appId = input.readString(3, false)
        guid = input.readString(4, false)
        oemPlatform = input.readInt(8, false)
        isSupportDolby = input.readInt(9, false)
        contentType = input.readInt(10, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(requestId, 0)
        output.writeInt(cmdId, 1)
        qua?.let { output.writeStruct(it, 2) }
        appId?.let { output.writeString(it, 3) }
        guid?.let { output.writeString(it, 4) }
        output.writeList(emptyList<Any>(), 5)
        output.writeList(emptyList<Any>(), 7)
        output.writeInt(oemPlatform, 8)
        output.writeInt(isSupportDolby, 9)
        output.writeInt(contentType, 10)
    }
}
