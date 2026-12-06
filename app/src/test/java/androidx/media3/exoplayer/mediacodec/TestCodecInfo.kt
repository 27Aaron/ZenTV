package androidx.media3.exoplayer.mediacodec

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi

/**
 * 单元测试里造 [MediaCodecInfo] 用。
 *
 * 它的构造函数不对外公开，只有它自己那个包里的代码调得到，所以这个文件放在它的包名下。
 * 只进单元测试，不进安装包；升级 media3 之后构造函数变了的话，这里会先编译不过。
 */
@androidx.annotation.OptIn(UnstableApi::class)
object TestCodecInfo {
    /** 一个 H.264 视频解码器。[hardware] 为真是硬解，否则是软解 */
    fun video(name: String, hardware: Boolean) = create(name, MimeTypes.VIDEO_H264, hardware)

    /** 一个 AAC 音频解码器 */
    fun audio(name: String) = create(name, MimeTypes.AUDIO_AAC, hardware = false)

    private fun create(name: String, mimeType: String, hardware: Boolean) = MediaCodecInfo(
        name,
        mimeType,
        /* codecMimeType= */ mimeType,
        /* capabilities= */ null,
        /* hardwareAccelerated= */ hardware,
        /* softwareOnly= */ !hardware,
        /* vendor= */ false,
        /* adaptive= */ false,
        /* tunneling= */ false,
        /* secure= */ false,
    )
}
