package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 登录票据。 */
class LoginToken : JceStruct() {
    var tokenAppID: String? = ""
    var tokenKeyType: Byte = 0
    var tokenValue: ByteArray? = null
    var tokenUin: String? = ""
    var isMainLogin: Boolean = true

    override fun readFrom(input: JceInputStream) {
        tokenAppID = input.readString(0, true)
        tokenKeyType = input.readByte(1, true)
        tokenValue = input.readBytes(2, true)
        tokenUin = input.readString(3, false)
        isMainLogin = input.readBoolean(4, false)
    }

    override fun writeTo(output: JceOutputStream) {
        tokenAppID?.let { output.writeString(it, 0) }
        output.writeByte(tokenKeyType, 1)
        tokenValue?.let { output.writeBytes(it, 2) }
        tokenUin?.let { output.writeString(it, 3) }
        output.writeBoolean(isMainLogin, 4)
    }
}
