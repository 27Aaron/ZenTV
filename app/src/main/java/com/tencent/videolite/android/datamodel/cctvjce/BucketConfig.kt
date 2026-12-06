package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct

/** 分桶配置。 */
class BucketConfig : JceStruct() {
    var bucketId: Int = 0
    var extra: String? = ""

    override fun readFrom(input: JceInputStream) {
        bucketId = input.readInt(0, true)
        extra = input.readString(1, false)
    }

    override fun writeTo(output: JceOutputStream) {
        output.writeInt(bucketId, 0)
        extra?.let { output.writeString(it, 1) }
    }
}
