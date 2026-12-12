package com.sifirepeater

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

const val SIFI_CAST_PORT = 9191
const val SIFI_CAST_MAGIC = 0x53494643
const val SIFI_CAST_VERSION = 1

const val CAST_TYPE_HELLO = 1
const val CAST_TYPE_VIDEO_CONFIG = 2
const val CAST_TYPE_VIDEO_FRAME = 3
const val CAST_TYPE_AUDIO_CONFIG = 4
const val CAST_TYPE_AUDIO_FRAME = 5
const val CAST_TYPE_END = 6

const val CAST_FLAG_KEY_FRAME = 1
const val MAX_CAST_PAYLOAD_BYTES = 16 * 1024 * 1024

data class CastVideoConfig(
    val mimeType: String,
    val width: Int,
    val height: Int,
    val csd0: ByteArray,
    val csd1: ByteArray?,
)

data class CastAudioConfig(
    val sampleRate: Int,
    val channelCount: Int,
    val bitsPerSample: Int,
)

/**
 * Writes the Sifi cast frame format. Every payload is length-prefixed so the
 * receiver can apply a hard size bound before allocating memory.
 */
class CastFrameWriter(output: OutputStream) {
    private val data = DataOutputStream(output)

    @Synchronized
    fun writeHello(message: String) {
        writeFrame(CAST_TYPE_HELLO, 0, 0, message.toByteArray(StandardCharsets.UTF_8))
    }

    @Synchronized
    fun writeVideoConfig(config: CastVideoConfig) {
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { out ->
            out.writeInt(config.width)
            out.writeInt(config.height)
            out.writeUTF(config.mimeType)
            out.writeInt(config.csd0.size)
            out.write(config.csd0)
            out.writeInt(config.csd1?.size ?: 0)
            config.csd1?.let { out.write(it) }
        }
        writeFrame(CAST_TYPE_VIDEO_CONFIG, 0, 0, payload.toByteArray())
    }

    @Synchronized
    fun writeVideoFrame(dataBytes: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        val flags = if (keyFrame) CAST_FLAG_KEY_FRAME else 0
        writeFrame(CAST_TYPE_VIDEO_FRAME, flags, ptsUs, dataBytes)
    }

    @Synchronized
    fun writeAudioConfig(config: CastAudioConfig) {
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { out ->
            out.writeInt(config.sampleRate)
            out.writeInt(config.channelCount)
            out.writeInt(config.bitsPerSample)
        }
        writeFrame(CAST_TYPE_AUDIO_CONFIG, 0, 0, payload.toByteArray())
    }

    @Synchronized
    fun writeAudioFrame(dataBytes: ByteArray, ptsUs: Long) {
        writeFrame(CAST_TYPE_AUDIO_FRAME, 0, ptsUs, dataBytes)
    }

    @Synchronized
    fun writeEnd() {
        writeFrame(CAST_TYPE_END, 0, 0, ByteArray(0))
    }

    private fun writeFrame(type: Int, flags: Int, ptsUs: Long, payload: ByteArray) {
        require(payload.size <= MAX_CAST_PAYLOAD_BYTES) { "Cast payload exceeds the size limit" }
        data.writeInt(SIFI_CAST_MAGIC)
        data.writeByte(SIFI_CAST_VERSION)
        data.writeByte(type)
        data.writeShort(flags)
        data.writeLong(ptsUs)
        data.writeInt(payload.size)
        data.write(payload)
        data.flush()
    }
}
