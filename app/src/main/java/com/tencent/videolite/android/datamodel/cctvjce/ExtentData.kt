package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 扩展数据。 */
class ExtentData : JceStruct() {
    var checkFlag: Int = 0
    var flagByte: Byte = 0
    var extra: String? = ""
    var bucketInfo: BucketConfig? = null

    override fun readFrom(input: JceInputStream) {
        checkFlag = input.readInt(0, false)
        flagByte = input.readByte(1, false)
        extra = input.readString(2, false)
        bucketInfo = input.readStructOrNull(3) { BucketConfig() }
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(checkFlag, 0)
        output.writeByte(flagByte, 1)
        extra?.let { output.writeString(it, 2) }
        bucketInfo?.let { output.writeStruct(it, 3) }
    }
}
