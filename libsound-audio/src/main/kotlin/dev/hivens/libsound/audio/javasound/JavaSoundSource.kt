package dev.hivens.libsound.audio.javasound

import dev.hivens.libsound.AudioException
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSource
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.Capability
import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.audio.SampleVolume
import dev.hivens.libsound.audio.ignoringFailure
import org.slf4j.LoggerFactory
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.TargetDataLine

/**
 * The capture counterpart of [JavaSoundSink]: a `TargetDataLine`, present on
 * every JVM.
 *
 * It exists for the reason the fallback exists at all, which is that something
 * has to work everywhere. What it loses is the same list the output side loses,
 * and for the same reason: JavaSound exposes no stream identity, no system
 * volume and no device selection worth offering, so a desktop cannot say which
 * application has the microphone open and a settings screen must not draw a
 * control that reaches nothing.
 *
 * It also cannot count what it dropped. A `TargetDataLine` reports how much is
 * waiting and never how much went past while nobody was reading, so
 * [overrunFrames] answers zero here, which is not the same as nothing having
 * been lost. The position has the same blind spot: it is the line's own count,
 * and the line does not see what it lost either, so a take recorded through a
 * stall comes out shorter than the time it took. The contract's relation between
 * the two still holds, because neither number counts the gap.
 */
internal class JavaSoundSource(
    private val bufferNanos: Long = DEFAULT_BUFFER_NANOS,
) : AudioSource {

    private val log = LoggerFactory.getLogger("libsound.JavaSound")

    // Volatile and never held under a lock across a blocking call: close() has
    // to reach the line while read() is parked inside it, and a lock shared
    // between the two would make the rescue impossible.
    @Volatile
    private var line: TargetDataLine? = null

    @Volatile
    private var openFormat: AudioFormat? = null

    @Volatile
    private var closed = false

    // Written by whoever calls setVolume and read by the thread that reads.
    @Volatile
    private var volumeValue = 1f

    override val capabilities: Capabilities = CAPABILITIES

    override val format: AudioFormat? get() = openFormat

    override val isOpen: Boolean get() = line != null && !closed

    /** Asked of the JVM, for the reason [JavaSoundSink.acceptedEncodings] is. */
    override val acceptedEncodings: Set<PcmEncoding> by lazy {
        JavaSoundFormats.acceptedFor(TargetDataLine::class.java, JavaSoundFormats.PROBE)
    }

    /** The same walk [open] makes, so the answer and the behaviour cannot drift. */
    override fun accepts(format: AudioFormat): Boolean = JavaSoundFormats.supportedForCapture(format)

    override fun open(format: AudioFormat) {
        if (closed) throw AudioException("source is closed")
        // AudioException rather than the argument check this used to be. A
        // consumer walks a ladder down from what the media is and catches what
        // the contract promises. An IllegalArgumentException goes straight past
        // it and out of the player.
        val javaFormat = JavaSoundFormats.javaFormatOf(format)
            ?: throw AudioException("JavaSound has no encoding for ${format.encoding}")
        if (!accepts(format)) throw AudioException("no JavaSound capture line takes $format")
        line?.let { old ->
            ignoringFailure { old.stop() }
            ignoringFailure { old.flush() }
            ignoringFailure { old.close() }
        }
        // Cleared before the new line is built, not after: a failure below must
        // not leave isOpen answering true against a closed line.
        line = null
        openFormat = null
        val bufferBytes = (format.bytesFor(format.framesFor(bufferNanos))).toInt()
            .coerceAtLeast(format.bytesPerFrame)
        val fresh = try {
            AudioSystem.getTargetDataLine(javaFormat).apply {
                open(javaFormat, bufferBytes)
                // The contract's first rule: open starts the device. A caller
                // that wants the line open and idle stops immediately after.
                start()
            }
        } catch (e: LineUnavailableException) {
            throw AudioException("no capture line for $format", e)
        } catch (e: IllegalArgumentException) {
            throw AudioException("capture format not supported: $format", e)
        }
        line = fresh
        openFormat = format
        // Asked again once there is a line to find. A close that ran since the
        // first line of this found none, and would leave this one open.
        if (closed) {
            close()
            throw AudioException("source is closed")
        }
        log.debug("capture line open: {} with a {} ms buffer", format, bufferNanos / 1_000_000)
    }

    override fun read(dst: ByteArray, offset: Int, length: Int) {
        val format = openFormat ?: throw AudioException("read before open")
        require(offset >= 0 && length >= 0 && offset + length <= dst.size) {
            "range $offset..${offset + length} outside array of ${dst.size}"
        }
        require(length % format.bytesPerFrame == 0) {
            "length ($length) must be a whole number of frames (${format.bytesPerFrame})"
        }
        // Read the field once, for the reason the sink does: close() can null it
        // while this is parked inside the line, and the local reference is what
        // keeps the object alive until the JDK returns from a closed line.
        val current = line ?: throw AudioException("read on a closed source")
        var filled = 0
        while (filled < length) {
            // In slices, so that what was recorded while the source was turned
            // down does not come back at the volume it is at by the end. What
            // the line had buffered already still does.
            val slice = minOf(length - filled, SampleVolume.SLICE_FRAMES * format.bytesPerFrame)
            val got = current.read(dst, offset + filled, slice)
            if (got <= 0) {
                if (closed || line == null) throw AudioException("source closed while reading")
                // A stopped or flushed line hands back nothing until it runs
                // again. Waiting costs something on purpose: spinning here burns
                // a core for as long as the line stays stopped.
                Thread.sleep(STALLED_POLL_MILLIS)
                continue
            }
            SampleVolume.scale(dst, offset + filled, got, format.encoding, volumeValue)
            filled += got
            if (filled < length && (closed || line == null)) {
                throw AudioException("source closed while reading")
            }
        }
    }

    override fun start() {
        line?.start()
    }

    override fun stop() {
        line?.stop()
    }

    override fun flush() {
        line?.flush()
    }

    override fun framePosition(): Long = line?.longFramePosition ?: 0L

    /**
     * What is waiting to be collected. The device's own share of the path is
     * not in it, because JavaSound does not report one.
     */
    override fun latencyNanos(): Long {
        val current = line ?: return 0L
        val format = openFormat ?: return 0L
        return format.nanosFor(format.framesIn(current.available().toLong()))
    }

    /** Always zero: nothing in a `TargetDataLine` counts what went past unread. */
    override fun overrunFrames(): Long = 0L

    /**
     * Applied to the samples as they are read, so a mute holds from the next
     * read on, for audio that was already waiting as well.
     */
    override fun setVolume(volume: Float) {
        // Not a number is no volume, and no sample can be scaled by it.
        if (!volume.isNaN()) volumeValue = volume.coerceIn(0f, 1f)
    }

    override fun volume(): Float = volumeValue

    override fun close() {
        closed = true
        val current = line
        line = null
        openFormat = null
        if (current != null) {
            // stop before close so a read parked inside the line comes back;
            // this is the only lever JavaSound offers, because the wait belongs
            // to the JDK rather than to us.
            ignoringFailure { current.stop() }
            ignoringFailure { current.flush() }
            ignoringFailure { current.close() }
        }
    }

    internal companion object {
        /**
         * The same reduced set the fallback sink reports, plus the one thing
         * this can do. No device selection, no stream identity, no system
         * volume, and no overrun count.
         */
        val CAPABILITIES: Capabilities = Capabilities.of(
            Capability.CAPTURE,
            Capability.DEVICE_POSITION,
        )

        /** 200 ms, matching the fallback sink and measured on the same reasoning. */
        const val DEFAULT_BUFFER_NANOS: Long = 200_000_000L

        private const val STALLED_POLL_MILLIS = 2L
    }
}
