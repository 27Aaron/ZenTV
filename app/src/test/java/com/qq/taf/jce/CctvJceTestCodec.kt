package com.qq.taf.jce

import com.tencent.videolite.android.datamodel.cctvjce.TVProgramInfo

/** 测试侧应答 JCE 编码辅助：生产代码已裁剪应答类的 writeTo，单测用这里构造线上字节流。 */
internal object CctvJceTestCodec {

    fun encode(struct: JceWritable, capacity: Int = 128): ByteArray =
        JceOutputStream(capacity).apply { struct.writeTo(this) }.toByteArray()

    fun writableProgramInfo(info: TVProgramInfo): JceWritable = object : JceWritable {
        override fun writeTo(output: JceOutputStream) {
            info.imageUrl?.let { output.writeString(it, 0) }
            info.title?.let { output.writeString(it, 1) }
            output.writeLong(info.startTimestamp, 2)
            output.writeLong(info.duration, 4)
            info.programTitle?.let { output.writeString(it, 6) }
        }
    }

    fun encodeProgramInfo(info: TVProgramInfo): ByteArray = encode(writableProgramInfo(info), 256)

    fun encodeProgramRecentListResponse(
        errCode: Int = 0,
        errMsg: String? = "",
        programInfos: Map<String, List<TVProgramInfo>> = emptyMap(),
        intervalSec: Long = 0,
    ): ByteArray = encode(object : JceWritable {
        override fun writeTo(output: JceOutputStream) {
            output.writeInt(errCode, 0)
            errMsg?.let { output.writeString(it, 1) }
            output.writeMap(
                programInfos.mapValues { (_, list) -> list.map(::writableProgramInfo) },
                2,
            )
            output.writeLong(intervalSec, 3)
        }
    })

    fun encodeResponseCommand(
        requestId: Int = -1,
        cmdId: Int,
        errCode: Int = 0,
        sUserid: String = "",
        body: ByteArray? = null,
    ): ByteArray = encode(object : JceWritable {
        override fun writeTo(output: JceOutputStream) {
            output.writeStruct(
                object : JceWritable {
                    override fun writeTo(output: JceOutputStream) {
                        output.writeInt(requestId, 0)
                        output.writeInt(cmdId, 1)
                        output.writeInt(errCode, 2)
                        output.writeString(sUserid, 3)
                    }
                },
                0,
            )
            body?.let { output.writeBytes(it, 1) }
        }
    })

    fun writableTimeShiftProgram(
        id: String? = "",
        startTimestamp: Long = 0,
        epgTime: String? = "",
        name: String? = "",
        copyRight: Int = 0,
        timeShiftFlag: Int = 0,
        duration: Int = 0,
        picScreenFlag: Int = 0,
        videoScreenFlag: Int = 0,
        image: String? = "",
    ): JceWritable = object : JceWritable {
        override fun writeTo(output: JceOutputStream) {
            id?.let { output.writeString(it, 0) }
            output.writeLong(startTimestamp, 1)
            epgTime?.let { output.writeString(it, 2) }
            name?.let { output.writeString(it, 3) }
            output.writeInt(copyRight, 4)
            output.writeInt(timeShiftFlag, 5)
            output.writeInt(duration, 6)
            output.writeInt(picScreenFlag, 7)
            output.writeInt(videoScreenFlag, 8)
            image?.let { output.writeString(it, 9) }
        }
    }

    fun encodeTimeShiftProgramResponse(
        errcode: Int = 0,
        errmsg: String? = "",
        programs: List<JceWritable> = emptyList(),
        timeShiftFlag: Int = 0,
        currentServerTime: Long = 0,
        title: String? = "",
    ): ByteArray = encode(object : JceWritable {
        override fun writeTo(output: JceOutputStream) {
            output.writeInt(errcode, 0)
            errmsg?.let { output.writeString(it, 1) }
            output.writeList(programs, 2)
            output.writeInt(timeShiftFlag, 3)
            output.writeLong(currentServerTime, 4)
            title?.let { output.writeString(it, 5) }
        }
    })
}
