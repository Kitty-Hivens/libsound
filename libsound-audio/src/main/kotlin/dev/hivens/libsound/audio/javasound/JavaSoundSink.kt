package dev.hivens.libsound.audio.javasound

import dev.hivens.libsound.AudioException
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.Capability
import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.audio.GroupVolume
import dev.hivens.libsound.audio.SampleVolume
import dev.hivens.libsound.audio.ignoringFailure
import org.slf4j.LoggerFactory
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.SourceDataLine
import kotlin.math.max

/**
 * The fallback that exists everywhere.
 *
 * On a PipeWire desktop this is not a separate audio path: JavaSound's default
 * mixer is the ALSA default, which `pipewire-alsa` routes into the same graph
 * `libpulse` reaches. The two backends differ by API, not by device -- which is
 * why the fallback loses stream identity, system volume and device selection.
 * ALSA could carry all three; JavaSound does not expose them.
 *
 * Three measured behaviours shape this class. They were probed rather than
 * assumed, because JavaSound's specification says almost nothing about the
 * playhead.
 *
 * 1. `SourceDataLine.open` does not start the line. The contract says [open]
 *    must, so [open] starts it.
 * 2. `flush()` credits every discarded frame as played -- the reported position
 *    jumps *forward* to the total ever written. See [flushCredit].
 * 3. The position only advances while writes are flowing, and tracks real time
 *    to within a percent when they are. Steady state is trustworthy. The
 *    transient after an open or a flush is not, which the seek handshake
 *    already avoids by freezing the device first.
 */
internal class JavaSoundSink(
    private val bufferNanos: Long = DEFAULT_BUFFER_NANOS,
    /** The volume and the mute, which are the group's for a sink in one. */
    private val slider: GroupVolume = GroupVolume(),
) : AudioSink {

    private val log = LoggerFactory.getLogger("libsound.JavaSound")

    // Volatile and never held under a lock across a blocking call: close() has
    // to reach the line while write() is parked inside it, and a lock shared
    // between the two would make the rescue impossible.
    @Volatile
    private var line: SourceDataLine? = null

    @Volatile
    private var openFormat: AudioFormat? = null

    @Volatile
    private var closed = false

    /**
     * Frames the device was credited with but never played.
     *
     * `flush()` moves the reported position forward by whatever was still
     * buffered. Rather than model that as "position equals frames written" --
     * which is this implementation's behaviour and not a documented one -- the
     * jump is measured each time: read the raw position on both sides of the
     * flush and accumulate the difference. A backend whose flush is honest
     * accumulates zero and the arithmetic disappears.
     */
    @Volatile
    private var flushCredit = 0L

    override val capabilities: Capabilities = CAPABILITIES

    override val format: AudioFormat? get() = openFormat

    override val isOpen: Boolean get() = line != null && !closed

    /**
     * Read out of the JVM rather than declared, because the JVM already knows.
     *
     * Computed once: the answer cannot change while a runtime runs, and the
     * probe walks every mixer it has.
     */
    override val acceptedEncodings: Set<PcmEncoding> by lazy {
        JavaSoundFormats.acceptedFor(SourceDataLine::class.java, JavaSoundFormats.PROBE)
    }

    /**
     * The same walk [open] makes, which is what keeps the two from drifting.
     *
     * The layout is not consulted, and [Capability.CHANNEL_PLACEMENT] is absent
     * to say so: a JavaSound line takes a channel count and offers nothing to
     * name the channels with.
     */
    override fun accepts(format: AudioFormat): Boolean = JavaSoundFormats.supportedForPlayback(format)

    override fun open(format: AudioFormat) {
        if (closed) throw AudioException("sink is closed")
        // AudioException rather than the argument check this used to be. A
        // consumer walks a ladder down from what the media is and catches what
        // the contract promises. An IllegalArgumentException goes straight past
        // it and out of the player.
        val javaFormat = JavaSoundFormats.javaFormatOf(format)
            ?: throw AudioException("JavaSound has no encoding for ${format.encoding}")
        if (!accepts(format)) throw AudioException("no JavaSound output line takes $format")
        // A reopen drops the old line first. Without this the previous line
        // keeps the device and its buffered tail.
        line?.let { old ->
            ignoringFailure { old.stop() }
            ignoringFailure { old.flush() }
            ignoringFailure { old.close() }
        }
        // Cleared before the new line is built, not after: a failure below must
        // not leave isOpen answering true and format handing back the previous
        // track's shape while the field points at a closed line.
        line = null
        openFormat = null
        flushCredit = 0
        val bufferBytes = (format.bytesFor(format.framesFor(bufferNanos))).toInt()
            .coerceAtLeast(format.bytesPerFrame)
        val fresh = try {
            AudioSystem.getSourceDataLine(javaFormat).apply {
                open(javaFormat, bufferBytes)
                // The contract's first rule. JavaSound splits open from start;
                // a caller wanting silence stops immediately after.
                start()
            }
        } catch (e: LineUnavailableException) {
            throw AudioException("no audio line for $format", e)
        } catch (e: IllegalArgumentException) {
            throw AudioException("audio format not supported: $format", e)
        }
        line = fresh
        openFormat = format
        // Asked again once there is a line to find. A close that ran since the
        // first line of this found none, and would leave this one open.
        if (closed) {
            close()
            throw AudioException("sink is closed")
        }
        log.debug("opened {} with a {} ms buffer", format, bufferNanos / 1_000_000)
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        val format = openFormat ?: throw AudioException("write before open")
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "range $offset..${offset + length} outside array of ${data.size}"
        }
        require(length % format.bytesPerFrame == 0) {
            "length ($length) must be a whole number of frames (${format.bytesPerFrame})"
        }
        // Read the field once: close() can null it while this is parked inside
        // the write, and the rescue works precisely because the local reference
        // keeps the object alive while the JDK returns from a closed line.
        val current = line ?: throw AudioException("write on a closed sink")
        // SourceDataLine.write returns early with a PARTIAL count when the line
        // is stopped, flushed or closed under it. Ignoring that count broke the
        // contract's central rule in the quietest possible way: the caller
        // believed every byte had gone out, advanced its stream position, and
        // the audio was dropped. It also made "close unblocks a write" pass for
        // the wrong reason -- the write returned normally instead of coming
        // back at all.
        var written = 0
        while (written < length) {
            // A copy even at full volume. The buffer is the caller's, and the JDK
            // copies the whole of whatever array it is given at every call.
            val from = offset + written
            val slice = data.copyOfRange(from, from + minOf(length - written, SampleVolume.SLICE_FRAMES * format.bytesPerFrame))
            SampleVolume.scale(slice, 0, slice.size, format.encoding, if (isMuted()) 0f else volume())
            val accepted = current.write(slice, 0, slice.size)
            if (accepted <= 0) {
                if (closed || line == null) throw AudioException("sink closed while writing")
                // A stopped or flushed line accepts nothing until it runs
                // again, so keep waiting, because close is what breaks this. The
                // wait has to cost something, though: spinning here burns a
                // core for as long as the line stays stopped, which is the
                // failure the WASAPI sink already sleeps to avoid.
                Thread.sleep(STALLED_POLL_MILLIS)
                continue
            }
            written += accepted
            if (written < length && (closed || line == null)) {
                throw AudioException("sink closed while writing")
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
        val current = line ?: return
        // Measure the jump instead of predicting it. Both readings come from
        // the same thread that owns the seek path, so nothing can slip between.
        val before = current.longFramePosition
        current.flush()
        val after = current.longFramePosition
        if (after > before) flushCredit += after - before
    }

    override fun framePosition(): Long {
        val raw = line?.longFramePosition ?: return 0L
        // Never negative: a backend whose flush behaves differently from the
        // measured one could leave the credit ahead of the raw reading, and a
        // negative playhead is worse than a stalled one.
        return max(0L, raw - flushCredit)
    }

    /**
     * How full the line is, which is all a `SourceDataLine` can say.
     *
     * Short of the whole path by whatever the hardware behind it adds, and
     * [Capability.TOTAL_LATENCY] is absent to say so. There is nothing in
     * JavaSound to ask: the line reports its own fill and the API carries no
     * notion of a device at all.
     */
    override fun latencyNanos(): Long {
        val current = line ?: return 0L
        val format = openFormat ?: return 0L
        val buffered = (current.bufferSize - current.available()).coerceAtLeast(0)
        return format.nanosFor(format.framesIn(buffered.toLong()))
    }

    /** What the line says it will take, which is what it blocks for want of. */
    override fun writableFrames(): Long {
        val current = line ?: return 0L
        val format = openFormat ?: return 0L
        return format.framesIn(current.available().toLong())
    }

    /**
     * Always zero, which [Capability.UNDERRUN_COUNT] is absent to say.
     *
     * A `SourceDataLine` exposes how much room it has and never how often it
     * ran out. The line draining to empty is visible only to whoever happens to
     * look at that moment, and a count assembled from that would be a count of
     * how often this code looked.
     */
    override fun underrunCount(): Long = 0L

    /** Applied to the samples as they are written, see [SampleVolume]. */
    override fun setVolume(volume: Float) {
        // Not a number is no volume, and no sample can be scaled by it.
        if (!volume.isNaN()) slider.set(volume.coerceIn(0f, 1f))
    }

    override fun volume(): Float = slider.volume ?: 1f

    /** Silent samples, for want of anything on the line that would be a mute. */
    override fun setMuted(muted: Boolean) = slider.setMuted(muted)

    override fun isMuted(): Boolean = slider.muted ?: false

    override fun close() {
        closed = true
        val current = line
        line = null
        openFormat = null
        if (current != null) {
            // stop before close so a write parked inside the line returns. This
            // is the only lever JavaSound offers, because the wait belongs to
            // the JDK rather than to us.
            ignoringFailure { current.stop() }
            ignoringFailure { current.flush() }
            ignoringFailure { current.close() }
        }
    }

    internal companion object {
        /**
         * Deliberately not DEVICE_ENUMERATION or DEVICE_SELECTION: the mixers
         * JavaSound can actually select are `plughw:*`, which take the hardware
         * exclusively and fight the sound server for it, and a device list whose
         * entries break playback is worse than no list.
         *
         * Not STREAM_VOLUME: the volume is applied to the samples here, so the
         * desktop's mixer neither shows it nor follows it. Not
         * STREAM_IDENTITY: the stream appears under whatever name the ALSA
         * client is given and nothing here can change it.
         *
         * Shared with the backend so the two can never disagree -- a backend
         * claiming less than its own sinks is what makes a consumer hide a
         * feature that works.
         */
        val CAPABILITIES: Capabilities = Capabilities.of(
            // Honest in steady state, measured to within a percent of real time.
            Capability.DEVICE_POSITION,
        )

        /**
         * 200 ms. Not a preference -- the measured floor. skinema found 100 ms
         * cleaner on an idle machine and intermittently glitchy with a build
         * running, and an underrun freezes a clock exactly like the stall it was
         * meant to avoid. A deterministic 200 ms beats a load-dependent freeze.
         */
        const val DEFAULT_BUFFER_NANOS: Long = 200_000_000L

        /**
         * How long to wait when the line accepts nothing.
         *
         * Short enough that a restarted line is fed within a frame of video,
         * long enough that a line left stopped costs nothing measurable.
         */
        private const val STALLED_POLL_MILLIS = 2L
    }
}
