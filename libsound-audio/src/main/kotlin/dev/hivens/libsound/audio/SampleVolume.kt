package dev.hivens.libsound.audio

import dev.hivens.libsound.PcmEncoding
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * A volume applied to the samples themselves.
 *
 * JavaSound has every volume and every mute from here, because the JDK has a
 * gain for some lines only: output of eight or sixteen bits in one or two
 * channels. A capture line has none, and neither has a wider or a surround
 * output, so a mute that went through the control left those at full level.
 * The two Linux backends take [silenceOf], for a mute the server is not to hear
 * of.
 */
internal object SampleVolume {

    /** Scales [length] bytes from [offset] in place. [volume] is linear, 0 to 1. */
    fun scale(data: ByteArray, offset: Int, length: Int, encoding: PcmEncoding, volume: Float) {
        if (volume == 1f || length == 0) return
        if (volume == 0f) {
            data.fill(silenceOf(encoding), offset, offset + length)
            return
        }
        val samples = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        for (at in offset until offset + length step encoding.bytesPerSample) {
            when (encoding) {
                PcmEncoding.U8 -> {
                    val centred = (data[at].toInt() and 0xFF) - U8_SILENCE
                    data[at] = ((centred * volume).roundToInt() + U8_SILENCE).toByte()
                }
                PcmEncoding.S16LE -> samples.putShort(at, (samples.getShort(at) * volume).roundToInt().toShort())
                PcmEncoding.S32LE -> samples.putInt(at, (samples.getInt(at) * volume.toDouble()).roundToLong().toInt())
                PcmEncoding.F32LE -> samples.putFloat(at, samples.getFloat(at) * volume)
                PcmEncoding.F64LE -> samples.putDouble(at, samples.getDouble(at) * volume)
            }
        }
    }

    /** The byte that silence is made of, in every sample of it. */
    fun silenceOf(encoding: PcmEncoding): Byte = if (encoding == PcmEncoding.U8) U8_SILENCE.toByte() else 0

    /**
     * How much goes through a line at a time, so that a volume changed during a
     * long write or read is heard within it. About a fiftieth of a second at
     * 48 kHz.
     */
    const val SLICE_FRAMES = 1_024

    private const val U8_SILENCE = 128
}
