package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 定位信息。 */
class Coordinates : JceStruct() {
    var type: Int = 0
    var latitude: Float = 0f
    var longitude: Float = 0f
    var accuracy: Double = 0.0

    override fun readFrom(input: JceInputStream) {
        type = input.readInt(0, false)
        latitude = input.readFloat(1, false)
        longitude = input.readFloat(2, false)
        accuracy = input.readDouble(3, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(type, 0)
        output.writeFloat(latitude, 1)
        output.writeFloat(longitude, 2)
        output.writeDouble(accuracy, 3)
    }
}
