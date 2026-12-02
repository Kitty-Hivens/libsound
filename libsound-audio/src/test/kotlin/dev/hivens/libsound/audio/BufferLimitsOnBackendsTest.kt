package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.DeviceId
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.SourceConfig
import dev.hivens.libsound.audio.pipewire.PipeWireBackend
import dev.hivens.libsound.audio.pulse.PulseBackend
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * A buffer depth nobody meant, handed to a real server.
 *
 * The rule is asserted in the core module. This is the half only a backend can
 * show: that every one of these opens a stream that runs, where a large enough
 * number used to overflow the ring's byte count and fail the open, and a zero or
 * a negative was floored differently on each backend.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BufferLimitsOnBackendsTest {

    private val format = AudioFormat(48_000, 2)

    private val nonsense = listOf(-1L, 0L, 1L, Long.MAX_VALUE)

    @Test
    fun `the native backend opens a working stream for any requested depth`() {
        val backend = PipeWireBackend.connectOrNull(APP_NAME)
        AudioTestGate.require("pipewire", backend != null, "no PipeWire graph reachable")
        // The default input, so only where a run named pipewire-capture: on a
        // developer's machine that is a microphone.
        checkNotNull(backend).use {
            exercise(it, capture = AudioTestGate.isRequired("pipewire-capture"), captureDevice = null)
        }
    }

    @Test
    fun `the libpulse backend opens a working stream for any requested depth`() {
        val backend = PulseBackend.connectOrNull(APP_NAME)
        AudioTestGate.require("pulse", backend != null, "no PulseAudio or PipeWire server reachable")
        checkNotNull(backend).use {
            // A monitor rather than the default input, the rule every libpulse
            // capture case keeps, so this records what the machine is playing.
            val monitor = checkNotNull(captureDeviceWithoutAMicrophone(it)) { "the server lists no monitor" }
            exercise(it, capture = true, captureDevice = monitor)
        }
    }

    private fun exercise(backend: AudioBackend, capture: Boolean, captureDevice: DeviceId?) {
        nonsense.forEach { requested ->
            withClue("sink with bufferNanos = $requested") {
                backend.createSink(SinkConfig(applicationName = APP_NAME, bufferNanos = requested)).use { sink ->
                    sink.open(format)
                    val tenth = ByteArray(format.sampleRate / 10 * format.bytesPerFrame)
                    sink.write(tenth, 0, tenth.size)
                    sink.isOpen shouldBe true
                }
            }
            if (capture) {
                withClue("source with bufferNanos = $requested") {
                    val config = SourceConfig(applicationName = APP_NAME, device = captureDevice, bufferNanos = requested)
                    backend.createSource(config).use { source ->
                        source.open(format)
                        val twentieth = ByteArray(format.sampleRate / 20 * format.bytesPerFrame)
                        source.read(twentieth, 0, twentieth.size)
                        source.isOpen shouldBe true
                    }
                }
            }
        }
    }

    private companion object {
        const val APP_NAME = "libsound buffer limits test"
    }
}
