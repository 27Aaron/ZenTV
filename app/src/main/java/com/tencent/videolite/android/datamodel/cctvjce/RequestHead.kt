package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 请求头。 */
class RequestHead : JceStruct() {
    var requestId: Int = 0
    var cmdId: Int = 0
    var qua: QUA? = null
    var appId: String? = ""
    var guid: String? = ""
    var token: List<LoginToken>? = null
    var logReport: LogReport? = null
    var extentAccountList: List<ExtentAccount>? = null
    var oemPlatform: Int = 0
    var isSupportDolby: Int = 0
    var contentType: Int = 0
    var safeInfo: SafeInfo? = null
    var busiExtent: BusinessExtent? = null

    override fun readFrom(input: JceInputStream) {
        requestId = input.readInt(0, true)
        cmdId = input.readInt(1, true)
        qua = input.readStructOrNull(2) { QUA() }
        appId = input.readString(3, false)
        guid = input.readString(4, false)
        token = input.readList(5, false) { it.readStruct(0) { LoginToken() } }
        logReport = input.readStructOrNull(6) { LogReport() }
        extentAccountList = input.readList(7, false) { it.readStruct(0) { ExtentAccount() } }
        oemPlatform = input.readInt(8, false)
        isSupportDolby = input.readInt(9, false)
        contentType = input.readInt(10, false)
        safeInfo = input.readStructOrNull(11) { SafeInfo() }
        busiExtent = input.readStructOrNull(12) { BusinessExtent() }
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(requestId, 0)
        output.writeInt(cmdId, 1)
        qua?.let { output.writeStruct(it, 2) }
        appId?.let { output.writeString(it, 3) }
        guid?.let { output.writeString(it, 4) }
        token?.let { output.writeList(it, 5) }
        logReport?.let { output.writeStruct(it, 6) }
        extentAccountList?.let { output.writeList(it, 7) }
        output.writeInt(oemPlatform, 8)
        output.writeInt(isSupportDolby, 9)
        output.writeInt(contentType, 10)
        safeInfo?.let { output.writeStruct(it, 11) }
        busiExtent?.let { output.writeStruct(it, 12) }
    }
}
