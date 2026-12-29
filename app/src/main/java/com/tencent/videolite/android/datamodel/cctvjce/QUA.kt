package com.tencent.videolite.android.datamodel.cctvjce

import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceWritable

/**
 * 客户端环境信息：除 [clientKey]（tag 16）外其余字段恒为默认值，
 * 按原 tag 升序写出完全一致的线上字节流（原空结构体字段 15/19 省略）。
 */
class QUA(var clientKey: String = "") : JceWritable {

    override fun writeTo(output: JceOutputStream) {
        output.writeString("", 0)
        output.writeString("", 1)
        for (tag in 2..4) output.writeInt(0, tag)
        output.writeString("", 5)
        for (tag in 6..8) output.writeInt(0, tag)
        for (tag in 9..14) output.writeString("", tag)
        output.writeString(clientKey, 16)
        for (tag in 17..18) output.writeString("", tag)
        for (tag in 20..21) output.writeString("", tag)
        for (tag in 22..26) output.writeInt(0, tag)
        for (tag in 27..29) output.writeString("", tag)
    }
}
