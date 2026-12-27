package dev.hivens.libsound.testing

import dev.hivens.libsound.AudioException
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.Capability
import dev.hivens.libsound.PcmEncoding
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * An [AudioSink] with the shape of real hardware and none of its unpredictability.
 *
 * The buffer is bounded and the playhead only moves when [consume] says so, so
 * a test can hold the sink genuinely mid-stream: a write parks when the buffer
 * fills, exactly as it would against a device, and the parking is observable
 * rather than inferred from a timing window. A fake that accepted everything
 * instantly would let every pacing bug pass, because nothing would ever wait.
 *
 * Every consumer's tests run against this -- including, downstream, the skinema
 * adapter's -- which is why it ships as a fixture instead of living in this
 * module's test sources.
 */
public class FakeAudioSink(
    /** How much the device holds before a write has to wait. */
    public val bufferFrames: Int = 4_800,
    override val capabilities: Capabilities = Capabilities.of(
        Capability.STREAM_VOLUME,
        Capability.VOLUME_GROUPS,
        Capability.STREAM_IDENTITY,
        Capability.DEVICE_POSITION,
        Capability.UNDERRUN_COUNT,
    ),
    /**
     * Everything, by default, because a fake exists to let a test drive the
     * shape it wants. A test about a refusal narrows it and the sink then
     * refuses exactly what it said it would.
     */
    override val acceptedEncodings: Set<PcmEncoding> = PcmEncoding.entries.toSet(),
) : AudioSink {

    private val lock = ReentrantLock()

    /** Signalled when the device drains, is closed, or starts running again. */
    private val roomAvailable = lock.newCondition()

    private var openFormat: AudioFormat? = null
    private var running = false
    private var closed = false

    private var bufferedFrames = 0L
    private var playedFrames = 0L
    private var underruns = 0L
    private var volumeValue = 1f
    private var mutedValue = false

    private val volumeHandlers = CopyOnWriteArrayList<(Float) -> Unit>()
    private val mutedHandlers = CopyOnWriteArrayList<(Boolean) -> Unit>()

    private val captured = ByteArrayOutputStream()

    /** Writes attempted while the device was stopped -- a deadlock waiting to happen. */
    public var writesWhileStopped: Int = 0
        private set

    /** How many times [open] has been called. A track switch reopens. */
    public var opens: Int = 0
        private set

    public var flushes: Int = 0
        private set

    /** Everything written since the last [open]. */
    public fun capturedBytes(): ByteArray = lock.withLock { captured.toByteArray() }

    /** Frames sitting in the device's buffer, written but not yet played. */
    public fun bufferedFrames(): Long = lock.withLock { bufferedFrames }

    override val format: AudioFormat? get() = lock.withLock { openFormat }

    override val isOpen: Boolean get() = lock.withLock { openFormat != null && !closed }

    /**
     * Play [frames] frames. The device's own progress, under the test's control:
     * this is what unparks a write waiting for room and what moves
     * [framePosition]. Playing more than is buffered plays what there is, and
     * counts the shortfall as an underrun, because that is exactly what a
     * device asking for audio nobody had ready is.
     */
    public fun consume(frames: Long) {
        lock.withLock {
            // A stopped device consumes nothing. That is what freezes the
            // position, and it is also why a write that fills the buffer while
            // stopped can never complete on its own.
            if (!running) return
            val actual = minOf(frames, bufferedFrames)
            if (actual < frames) underruns++
            bufferedFrames -= actual
            playedFrames += actual
            if (actual > 0) roomAvailable.signalAll()
        }
    }

    /** Play everything buffered. */
    public fun consumeAll() {
        lock.withLock { consume(bufferedFrames) }
    }

    /**
     * A person moves this sink's slider in the system's mixer to [volume], where
     * the sink is in a volume group.
     *
     * The handlers have been called by the time this returns, on the calling
     * thread, so a test has nothing to wait for. A backend calls them on a
     * thread of its own.
     */
    public fun moveSlider(volume: Float) {
        check(isOpen) { "a sink that is not open has no row in a mixer" }
        val place = volume.coerceIn(0f, 1f)
        val news = lock.withLock { (volumeValue != place).also { volumeValue = place } }
        if (news) volumeHandlers.forEach { it(place) }
    }

    /** The same person mutes the row or unmutes it, on the terms of [moveSlider]. */
    public fun pressMute(muted: Boolean) {
        check(isOpen) { "a sink that is not open has no row in a mixer" }
        val news = lock.withLock { (mutedValue != muted).also { mutedValue = muted } }
        if (news) mutedHandlers.forEach { it(muted) }
    }

    override fun open(format: AudioFormat) {
        lock.withLock {
            if (closed) throw AudioException("sink is closed")
            // The same refusal a real backend owes, so a suite driving this
            // fake meets the shape it would meet against hardware.
            if (!accepts(format)) throw AudioException("this fake takes $acceptedEncodings, not ${format.encoding}")
            openFormat = format
            // A reopen drops the previous stream and its tail, and the position
            // restarts -- the two rules a re-anchoring clock depends on.
            bufferedFrames = 0
            playedFrames = 0
            underruns = 0
            captured.reset()
            opens++
            // Started, not merely prepared: a caller wanting silence stops next.
            running = true
            roomAvailable.signalAll()
        }
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        val format = lock.withLock {
            openFormat ?: throw AudioException("write before open")
        }
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "range $offset..${offset + length} outside array of ${data.size}"
        }
        require(length % format.bytesPerFrame == 0) {
            "length ($length) must be a whole number of frames (${format.bytesPerFrame})"
        }
        val frames = format.framesIn(length.toLong())
        lock.withLock {
            if (!running) writesWhileStopped++
            var remaining = frames
            var cursor = offset
            while (remaining > 0) {
                if (closed) throw AudioException("sink closed while writing")
                val room = bufferFrames - bufferedFrames
                if (room <= 0) {
                    // Parked exactly where a real device parks. Nothing here
                    // drains on its own. The test drives it, or close() breaks it.
                    roomAvailable.await()
                    continue
                }
                val chunk = minOf(room, remaining)
                val bytes = (chunk * format.bytesPerFrame).toInt()
                captured.write(data, cursor, bytes)
                cursor += bytes
                bufferedFrames += chunk
                remaining -= chunk
            }
        }
    }

    override fun start() {
        lock.withLock {
            running = true
            roomAvailable.signalAll()
        }
    }

    override fun stop() {
        lock.withLock { running = false }
    }

    override fun flush() {
        lock.withLock {
            bufferedFrames = 0
            flushes++
            roomAvailable.signalAll()
        }
    }

    /**
     * Frames played since [open]. Frozen while stopped -- [consume] is the only
     * thing that moves it, and a stopped device is one nothing consumes from.
     */
    override fun framePosition(): Long = lock.withLock { playedFrames }

    override fun latencyNanos(): Long = lock.withLock {
        openFormat?.nanosFor(bufferedFrames) ?: 0L
    }

    /** Room left in the bounded buffer, which is exactly where [write] parks. */
    override fun writableFrames(): Long = lock.withLock {
        if (openFormat == null || closed) 0L else (bufferFrames - bufferedFrames).coerceAtLeast(0)
    }

    /** Times [consume] asked for more than was buffered, since the last [open]. */
    override fun underrunCount(): Long = lock.withLock { underruns }

    override fun setVolume(volume: Float) {
        lock.withLock { volumeValue = volume.coerceIn(0f, 1f) }
    }

    override fun volume(): Float = lock.withLock { volumeValue }

    /** Called by [moveSlider] and by nothing else here. */
    override fun onVolumeChanged(handler: (Float) -> Unit): () -> Unit {
        val own: (Float) -> Unit = { handler(it) }
        volumeHandlers += own
        return { volumeHandlers -= own }
    }

    override fun setMuted(muted: Boolean) {
        lock.withLock { mutedValue = muted }
    }

    override fun isMuted(): Boolean = lock.withLock { mutedValue }

    /** Called by [pressMute] and by nothing else here. */
    override fun onMutedChanged(handler: (Boolean) -> Unit): () -> Unit {
        val own: (Boolean) -> Unit = { handler(it) }
        mutedHandlers += own
        return { mutedHandlers -= own }
    }

    override fun close() {
        volumeHandlers.clear()
        mutedHandlers.clear()
        lock.withLock {
            closed = true
            openFormat = null
            running = false
            // The point of the rule: whoever is parked in write() is freed here,
            // because they cannot free themselves.
            roomAvailable.signalAll()
        }
    }
}
