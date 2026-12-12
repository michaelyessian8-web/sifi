package com.sifirepeater.receiver

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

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

data class CastFrame(
    val type: Int,
    val flags: Int,
    val ptsUs: Long,
    val payload: ByteArray,
)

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

class CastFrameReader(input: InputStream) {
    private val data = DataInputStream(input)

    fun readFrame(): CastFrame {
        val magic = data.readInt()
        if (magic != SIFI_CAST_MAGIC) {
            throw IOException("Not a Sifi cast stream.")
        }
        val version = data.readUnsignedByte()
        if (version != SIFI_CAST_VERSION) {
            throw IOException("Unsupported Sifi cast version $version.")
        }
        val type = data.readUnsignedByte()
        val flags = data.readUnsignedShort()
        val ptsUs = data.readLong()
        val length = data.readInt()
        if (length !in 0..MAX_CAST_PAYLOAD_BYTES) {
            throw IOException("Cast frame exceeds the size limit.")
        }
        val payload = ByteArray(length)
        data.readFully(payload)
        return CastFrame(type, flags, ptsUs, payload)
    }
}

fun parseVideoConfig(payload: ByteArray): CastVideoConfig {
    val input = DataInputStream(ByteArrayInputStream(payload))
    val width = input.readInt()
    val height = input.readInt()
    val mimeType = input.readUTF()
    val csd0Length = input.readInt()
    if (csd0Length !in 0..MAX_CAST_PAYLOAD_BYTES) {
        throw IOException("Invalid video codec config.")
    }
    val csd0 = ByteArray(csd0Length)
    input.readFully(csd0)
    val csd1Length = input.readInt()
    if (csd1Length !in 0..MAX_CAST_PAYLOAD_BYTES) {
        throw IOException("Invalid video codec config.")
    }
    val csd1 = if (csd1Length > 0) {
        ByteArray(csd1Length).also { input.readFully(it) }
    } else {
        null
    }
    if (width !in 1..8_192 || height !in 1..8_192) {
        throw IOException("Invalid video dimensions ${width}x$height.")
    }
    return CastVideoConfig(mimeType, width, height, csd0, csd1)
}

fun parseAudioConfig(payload: ByteArray): CastAudioConfig {
    val input = DataInputStream(ByteArrayInputStream(payload))
    val sampleRate = input.readInt()
    val channelCount = input.readInt()
    val bitsPerSample = input.readInt()
    if (sampleRate !in 8_000..192_000 || channelCount !in 1..2 || bitsPerSample != 16) {
        throw IOException("Unsupported audio configuration.")
    }
    return CastAudioConfig(sampleRate, channelCount, bitsPerSample)
}
