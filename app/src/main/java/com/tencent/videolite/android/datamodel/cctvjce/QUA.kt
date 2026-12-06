package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 客户端环境信息。 */
class QUA : JceStruct() {
    var versionName: String = ""
    var versionCode: String = ""
    var screenWidth: Int = 0
    var screenHeight: Int = 0
    var platform: Int = 0
    var platformVersion: String? = ""
    var markerId: Int = 0
    var networkMode: Int = 0
    var densityDpi: Int = 0
    var channelId: String? = ""
    var imei: String? = ""
    var imsi: String? = ""
    var idfa: String? = ""
    var omgId: String? = ""
    var extent: String? = ""
    var extentData: ExtentData? = null
    var clientKey: String? = ""
    var mac: String? = ""
    var serverid: String? = ""
    var coordinates: Coordinates? = null
    var deviceId: String? = ""
    var deviceModel: String? = ""
    var deviceType: Int = 0
    var mobileISP: Int = 0
    var areaMode: Int = 0
    var countryCode: Int = 0
    var langCode: Int = 0
    var appSubVersion: String? = ""
    var v4ip: String? = ""
    var qimei: String? = ""

    override fun readFrom(input: JceInputStream) {
        versionName = input.readString(0, true) ?: ""
        versionCode = input.readString(1, true) ?: ""
        screenWidth = input.readInt(2, false)
        screenHeight = input.readInt(3, false)
        platform = input.readInt(4, false)
        platformVersion = input.readString(5, false)
        markerId = input.readInt(6, false)
        networkMode = input.readInt(7, false)
        densityDpi = input.readInt(8, false)
        channelId = input.readString(9, false)
        imei = input.readString(10, false)
        imsi = input.readString(11, false)
        idfa = input.readString(12, false)
        omgId = input.readString(13, false)
        extent = input.readString(14, false)
        extentData = input.readStructOrNull(15) { ExtentData() }
        clientKey = input.readString(16, false)
        mac = input.readString(17, false)
        serverid = input.readString(18, false)
        coordinates = input.readStructOrNull(19) { Coordinates() }
        deviceId = input.readString(20, false)
        deviceModel = input.readString(21, false)
        deviceType = input.readInt(22, false)
        mobileISP = input.readInt(23, false)
        areaMode = input.readInt(24, false)
        countryCode = input.readInt(25, false)
        langCode = input.readInt(26, false)
        appSubVersion = input.readString(27, false)
        v4ip = input.readString(28, false)
        qimei = input.readString(29, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeString(versionName, 0)
        output.writeString(versionCode, 1)
        output.writeInt(screenWidth, 2)
        output.writeInt(screenHeight, 3)
        output.writeInt(platform, 4)
        platformVersion?.let { output.writeString(it, 5) }
        output.writeInt(markerId, 6)
        output.writeInt(networkMode, 7)
        output.writeInt(densityDpi, 8)
        channelId?.let { output.writeString(it, 9) }
        imei?.let { output.writeString(it, 10) }
        imsi?.let { output.writeString(it, 11) }
        idfa?.let { output.writeString(it, 12) }
        omgId?.let { output.writeString(it, 13) }
        extent?.let { output.writeString(it, 14) }
        extentData?.let { output.writeStruct(it, 15) }
        clientKey?.let { output.writeString(it, 16) }
        mac?.let { output.writeString(it, 17) }
        serverid?.let { output.writeString(it, 18) }
        coordinates?.let { output.writeStruct(it, 19) }
        deviceId?.let { output.writeString(it, 20) }
        deviceModel?.let { output.writeString(it, 21) }
        output.writeInt(deviceType, 22)
        output.writeInt(mobileISP, 23)
        output.writeInt(areaMode, 24)
        output.writeInt(countryCode, 25)
        output.writeInt(langCode, 26)
        appSubVersion?.let { output.writeString(it, 27) }
        v4ip?.let { output.writeString(it, 28) }
        qimei?.let { output.writeString(it, 29) }
    }
}
