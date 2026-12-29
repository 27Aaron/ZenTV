package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceReadable

/** 应答头。只保留调用方读取的 [errCode]，其余必填字段仅校验存在与类型。 */
class ResponseHead : JceReadable {
    var errCode: Int = 0

    override fun readFrom(input: JceInputStream) {
        input.readInt(0, true)
        input.readInt(1, true)
        errCode = input.readInt(2, true)
        input.readString(3, true)
    }
}
