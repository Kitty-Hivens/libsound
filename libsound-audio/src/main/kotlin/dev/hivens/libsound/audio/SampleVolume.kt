package dev.hivens.libsound.audio

import dev.hivens.libsound.PcmEncoding
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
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
 * of, and [OwnStream] has a hush of our own streams from here.
 */
internal object SampleVolume {

    /** Scales [length] bytes from [offset] in place. [volume] is linear, 0 to 1. */
    fun scale(data: ByteArray, offset: Int, length: Int, encoding: PcmEncoding, volume: Float) {
        if (volume != 1f && length != 0) {
            scale(MemorySegment.ofArray(data), offset.toLong(), length.toLong(), encoding, volume)
        }
    }

    /** The same for memory of any kind, and without an allocation, for a callback that may not make one. */
    fun scale(samples: MemorySegment, offset: Long, length: Long, encoding: PcmEncoding, volume: Float) {
        if (volume == 1f) return
        val end = offset + length
        var at = offset
        if (volume == 0f) {
            val silence = silenceOf(encoding)
            while (at < end) samples.set(ValueLayout.JAVA_BYTE, at++, silence)
            return
        }
        val step = encoding.bytesPerSample
        while (at < end) {
            when (encoding) {
                PcmEncoding.U8 -> {
                    val centred = (samples.get(ValueLayout.JAVA_BYTE, at).toInt() and 0xFF) - U8_SILENCE
                    samples.set(ValueLayout.JAVA_BYTE, at, ((centred * volume).roundToInt() + U8_SILENCE).toByte())
                }
                PcmEncoding.S16LE -> samples.set(S16, at, (samples.get(S16, at) * volume).roundToInt().toShort())
                PcmEncoding.S32LE -> samples.set(S32, at, (samples.get(S32, at) * volume.toDouble()).roundToLong().toInt())
                PcmEncoding.F32LE -> samples.set(F32, at, samples.get(F32, at) * volume)
                PcmEncoding.F64LE -> samples.set(F64, at, samples.get(F64, at) * volume)
            }
            at += step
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

    private val S16 = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
    private val S32 = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
    private val F32 = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
    private val F64 = ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
}
