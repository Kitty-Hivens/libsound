package dev.hivens.libsound.audio

import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.audio.javasound.SampleVolume
import io.kotest.assertions.withClue
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class SampleVolumeTest {

    /** Full scale both ways, the middle, and one ordinary value, as a fraction of full scale. */
    private val levels = listOf(1.0, -1.0, 0.0, 0.25)

    @Test
    fun `every encoding comes out at the volume it was scaled to`() {
        PcmEncoding.entries.forEach { encoding ->
            val data = encoded(encoding, levels)
            SampleVolume.scale(data, 0, data.size, encoding, 0.5f)
            decoded(encoding, data).zip(levels).forEach { (scaled, level) ->
                // One step of eight bits is the coarsest of the five.
                withClue("$encoding at $level") { scaled shouldBe (level / 2 plusOrMinus 1.0 / 128) }
            }
        }
    }

    @Test
    fun `nothing is silence and not nearly silence, in every encoding`() {
        PcmEncoding.entries.forEach { encoding ->
            val data = encoded(encoding, levels)
            SampleVolume.scale(data, 0, data.size, encoding, 0f)
            withClue(encoding.name) { decoded(encoding, data) shouldBe List(levels.size) { 0.0 } }
        }
    }

    @Test
    fun `only the range asked for is touched, and full volume touches nothing`() {
        val before = encoded(PcmEncoding.S16LE, levels)
        val part = before.copyOf()
        SampleVolume.scale(part, 2, 2, PcmEncoding.S16LE, 0f)
        decoded(PcmEncoding.S16LE, part)[1] shouldBe 0.0
        part[0] shouldBe before[0]
        part.drop(4) shouldBe before.drop(4)

        val full = before.copyOf()
        SampleVolume.scale(full, 0, full.size, PcmEncoding.S16LE, 1f)
        full.toList() shouldBe before.toList()
    }

    private fun encoded(encoding: PcmEncoding, levels: List<Double>): ByteArray {
        val buffer = ByteBuffer.allocate(levels.size * encoding.bytesPerSample).order(ByteOrder.LITTLE_ENDIAN)
        levels.forEach { level ->
            when (encoding) {
                PcmEncoding.U8 -> buffer.put((level * 127 + 128).roundToInt().toByte())
                PcmEncoding.S16LE -> buffer.putShort((level * Short.MAX_VALUE).roundToInt().toShort())
                PcmEncoding.S32LE -> buffer.putInt((level * Int.MAX_VALUE).roundToLong().toInt())
                PcmEncoding.F32LE -> buffer.putFloat(level.toFloat())
                PcmEncoding.F64LE -> buffer.putDouble(level)
            }
        }
        return buffer.array()
    }

    private fun decoded(encoding: PcmEncoding, data: ByteArray): List<Double> {
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        return List(data.size / encoding.bytesPerSample) {
            when (encoding) {
                PcmEncoding.U8 -> ((buffer.get().toInt() and 0xFF) - 128) / 127.0
                PcmEncoding.S16LE -> buffer.getShort() / Short.MAX_VALUE.toDouble()
                PcmEncoding.S32LE -> buffer.getInt() / Int.MAX_VALUE.toDouble()
                PcmEncoding.F32LE -> buffer.getFloat().toDouble()
                PcmEncoding.F64LE -> buffer.getDouble()
            }
        }
    }
}
