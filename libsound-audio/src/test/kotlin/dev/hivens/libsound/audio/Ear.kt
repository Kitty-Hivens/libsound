package dev.hivens.libsound.audio

import dev.hivens.libsound.DeviceId
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * What a device plays, taken off its monitor by `parec`, which is not this
 * library.
 */
internal class Ear(private val device: DeviceId, name: String) : AutoCloseable {

    /** The loudest of the last tenth of a second, linear, or null until there has been one. */
    @Volatile
    private var level: Double? = null

    private val recorder = ProcessBuilder(
        "parec", "--client-name=$name", "--device=${device.value}.monitor",
        "--format=s16le", "--rate=48000", "--channels=2", "--latency-msec=20",
    ).redirectError(ProcessBuilder.Redirect.DISCARD).start()

    private val listening = Thread({ runCatching { listen() } }, "libsound-ear").apply {
        isDaemon = true
        start()
    }

    fun shouldHear(expected: Double) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (System.nanoTime() < deadline) {
            if (level?.let { abs(it - expected) < 0.03 } == true) return
            Thread.sleep(50)
        }
        // The server starts a recording once it is linked, so nothing at
        // all is a different failure from a wrong level.
        val heard = level ?: throw AssertionError("nothing links the recorder to $device, it was handed no audio")
        throw AssertionError("$device is heard at $heard and not at $expected")
    }

    private fun listen() {
        while (true) {
            val tenth = recorder.inputStream.readNBytes(TENTH_BYTES)
            if (tenth.size < TENTH_BYTES) return
            level = (tenth.indices step 2).maxOf { at ->
                abs(((tenth[at + 1].toInt() shl 8) or (tenth[at].toInt() and 0xFF)).toShort().toInt())
            } / 32_768.0
        }
    }

    override fun close() {
        recorder.destroyForcibly().waitFor()
        listening.join(TimeUnit.SECONDS.toMillis(5))
    }

    private companion object {
        const val TIMEOUT_NANOS = 15_000_000_000L

        /** A tenth of a second of 16-bit stereo at 48 kHz. */
        const val TENTH_BYTES = 19_200
    }
}
