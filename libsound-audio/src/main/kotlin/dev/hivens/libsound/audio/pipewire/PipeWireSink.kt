package dev.hivens.libsound.audio.pipewire

import dev.hivens.libsound.AudioException
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.Capability
import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.PcmRingBuffer
import dev.hivens.libsound.audio.realtime.RealtimeThreads
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.audio.GroupVolume
import dev.hivens.libsound.audio.GroupVolumes
import dev.hivens.libsound.audio.OwnProperties
import dev.hivens.libsound.audio.OwnStream
import dev.hivens.libsound.audio.OwnStreams
import dev.hivens.libsound.audio.SampleVolume
import dev.hivens.libsound.audio.identityOfVolume
import dev.hivens.libsound.audio.ignoringFailure
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * An [AudioSink] over a `pw_stream`, with nothing between it and the graph.
 *
 * What this backend is for is in section 13 of the plan, and it is not speed.
 * It is that the compatibility layer decides what the library can say about a
 * stream, and it says less than the graph can hear: eighteen of the thirty-six
 * channel positions a decoder sends against the graph's twenty-six, no 64-bit
 * float at all, and a `node.latency` the shim recomputes. Those refusals were
 * reported as the platform's.
 *
 * ## The graph pulls, the contract pushes
 *
 * `PW_STREAM_FLAG_MAP_BUFFERS` hands the process callback a mapped buffer to
 * fill, which is CoreAudio's shape rather than libpulse's. So a
 * [PcmRingBuffer] sits between the consumer's blocking write and the callback,
 * exactly as `CoreAudioSink` does, and the pacing rule holds for the same
 * reason: the write returns when the callback has taken the frames, not when
 * they were queued.
 *
 * ## The playhead is counted, not read off the clock
 *
 * `pw_time.ticks` is the graph's own clock, described by the header as the time
 * the remote end is reading and monotonically increasing. Whether it keeps
 * advancing through an underrun on frames this stream never provided has not
 * been measured, and section 13.10 of the plan says so rather than this
 * pretending otherwise. What is reported is the count of frames the callback
 * actually took out of the ring, which is right either way and needs no such
 * measurement. `pa_stream_get_time` and `AudioTimeStamp.mSampleTime` each had
 * that trap and each needed a different correction, so counting is the answer
 * that does not depend on which kind this turns out to be.
 *
 * ## Which thread the process callback runs on, and what it may do there
 *
 * This connection's own loop thread, not the graph's real-time one.
 * `PW_STREAM_FLAG_RT_PROCESS` is what moves it, and it is not set: the
 * measurement behind that is on [SpaAbi.STREAM_FLAG_RT_PROCESS]. What the flag
 * decides is where a stall lands. Without it a late callback is this stream's
 * own problem, and with it the node is on the graph's real-time thread and a
 * stall becomes an xrun for every client sharing that graph.
 *
 * The callback is written to the tighter rule regardless, because the ring is
 * shared with a consumer's writer and the graph is waiting on it either way.
 * It takes the ring's lock, copies, silences the copy where the sink is muted,
 * and does nothing else: no allocation beyond reinterpreting a mapped pointer,
 * no logging, no native call back into the library. A garbage collection can
 * still land on it and be heard, which is true of every JVM audio path, and the
 * honest mitigation is the ring depth rather than a claim that it cannot
 * happen.
 */
internal class PipeWireSink(
    private val loop: PipeWireLoop,
    private val config: SinkConfig,
    private val baseCapabilities: Capabilities,
    /**
     * The connection that watches the graph, for the half of the underrun
     * count this stream cannot see about itself. Null leaves that half at zero
     * and the other half unchanged.
     */
    private val registry: PipeWireRegistry? = null,
    /** The volume groups of the backend this sink came from. */
    private val volumes: GroupVolumes,
) : AudioSink, GroupVolume.Member {

    /** The slider this sink is under, or null where it has a volume of its own. */
    private val group: GroupVolume? = volumes.of(config)

    private val volumeHandlers = volumes.handlers()

    /** Where a hush turns this stream down, and the name a mixer finds it by. */
    private val ownStream = OwnStream()

    private val ownName = OwnStreams.newName()

    /**
     * Which node on the graph this stream became, or [SpaAbi.ID_ANY] before it
     * became one.
     *
     * The profiler names nodes by this, so it is what picks this stream's own
     * row out of the graph's account of a cycle. Learned from the stream once
     * it has a node rather than asked for at connect, because a stream that has
     * just been connected does not have one yet.
     */
    @Volatile
    internal var nodeId = SpaAbi.ID_ANY
        private set

    /** The largest count reported so far in this open, which is what makes it monotonic. */
    private val highWater = AtomicLong(0)

    /**
     * The base set, plus the one entry decided per thread at runtime.
     *
     * [Capability.REALTIME_THREAD] cannot be a constant: whether the worker
     * runs at a priority that will not be preempted depends on a caller asking
     * for it and a system service agreeing, and a consumer offering the lowest
     * latency profile needs to know which of those happened.
     */
    override val capabilities: Capabilities
        get() = if (realtimeGranted) {
            Capabilities(baseCapabilities.supported + Capability.REALTIME_THREAD)
        } else {
            baseCapabilities
        }

    private val log = LoggerFactory.getLogger("libsound.PipeWire")

    /** Per thread, because the promotion is per thread and so is the refusal. */
    private val promotionAttempted = ThreadLocal.withInitial { false }

    @Volatile
    private var realtimeGranted = false

    private val realtimeRefusalLogged = AtomicBoolean(false)


    private val lib = loop.lib

    private val closed = AtomicBoolean(false)

    /**
     * The stream, read and written only under the loop lock.
     *
     * Volatile is not enough on its own and the reason is worth stating: a
     * caller that reads the pointer into a local and calls through it
     * afterwards is safe when the local keeps a Java object alive, and this
     * local is an address. So the read, the null check and the call all happen
     * inside one `loop.locked`, which is the same lock [disconnectStream]
     * destroys under. Reading it outside and calling inside would leave the
     * destroy free to run in between.
     */
    @Volatile
    private var stream: MemorySegment = MemorySegment.NULL

    @Volatile
    private var openFormat: AudioFormat? = null

    /** The volume of a sink in no group. One in a group has the group's. */
    @Volatile
    private var volumeValue = 1f

    /**
     * The mute of a sink in no group, which [fill] carries out. False for good
     * in a group, which has its own.
     */
    @Volatile
    private var mutedValue = false

    /**
     * Whether this open has yet to send the stream its volume, read and written
     * under the loop lock.
     *
     * [open] itself is too early, twice over. The library drops a control the
     * node has not described to it yet, and the description arrives after the
     * stream has left CONNECTING. The session manager then writes the volume it
     * remembers for the application over what the node has. It does so before it
     * links the stream, and a stream runs only once it is linked, so the first
     * STREAMING is past both. That state is announced before the first period
     * is asked for, so nothing is heard at another volume.
     *
     * Once for an open, because a change that comes from outside after that is
     * somebody's decision.
     *
     * A stream that was stopped before it ran waits for that state as long as it
     * stays stopped, with a row in the mixer all the while. A sink in a group is
     * settled earlier, see [settleOnceLinked]. Only where the stream is linked to
     * nothing is a slider moved in between still taken for one put back, and lost.
     */
    @Volatile
    private var volumeOwed = false

    /** The sync whose answer comes behind the last of what the session manager put back, or null. */
    private var linkedSync: Int? = null

    /** Which open this is, for an answer that outlives the stream it was asked about. */
    private var opening = 0

    private var stopWatching: (() -> Unit)? = null

    /**
     * What the graph last said each channel of this stream is at, or null before
     * it has said. Read and written under the loop lock, like the four below it.
     */
    private var channelVolumes: FloatArray? = null

    /** Whether the graph last said that this stream is muted. */
    private var streamMuted = false

    /**
     * The last of those with something to hear in it, which is where the balance
     * comes from: a stream turned down to nothing has none. Kept over a reopen.
     */
    private var balance: FloatArray? = null

    private var channelCount = 0

    /** Set for the length of our own change, whose echo arrives inside the call. */
    private var sending = false

    /** Frames of real audio the callback has handed to the graph. */
    private val framesRendered = AtomicLong(0)

    /** Periods the callback could not fill from the ring. */
    private val underruns = AtomicLong(0)

    /**
     * Whether anybody has started feeding this sink since [open].
     *
     * The contract says open starts the device, so the graph pulls from the
     * moment it returns and every period before the first write comes up short.
     * Counting those would make the number a consumer watches to decide whether
     * it asked for too short a buffer report a guaranteed burst at every open
     * and every track change, which is noise in the one place the count is
     * supposed to be signal.
     */
    @Volatile
    private var fed = false

    /** Read by the process callback, and replaced wholesale on each open. */
    @Volatile
    private var ring: PcmRingBuffer? = null

    /** Pre-allocated so the callback never allocates. Sized at open. */
    @Volatile
    private var scratch: ByteArray = ByteArray(0)

    @Volatile
    private var frameBytes = 0

    /** What a period with nothing to hear is filled with, by the encoding of this open. */
    @Volatile
    private var silence: Byte = 0

    /**
     * Why the callback last went quiet, reported from [close] rather than from
     * the callback.
     *
     * Logging on the graph's thread allocates and may take a lock the logging
     * backend holds, which turns one bad period into several. A volatile write
     * costs nothing and loses nothing.
     */
    @Volatile
    private var renderFailure: String? = null

    /**
     * Why the server ended this stream, or null while it has not.
     *
     * Set before the ring is closed, so a writer the close wakes finds it.
     */
    @Volatile
    private var endedBecause: String? = null

    /**
     * What the server last complained of, read and written under the loop lock.
     *
     * Not an end by itself: a stream with nowhere to play is told so, and plays
     * once there is somewhere. Kept because an end that follows a complaint
     * arrives without a reason of its own.
     */
    private var complaint: String? = null

    /**
     * Holds the events struct and its upcall stubs, and outlives every callback
     * by construction: it is closed only after the stream has been destroyed
     * under the loop lock, which is the point past which none can be in flight.
     */
    private val stubArena: Arena = Arena.ofShared()

    override val format: AudioFormat? get() = openFormat

    override val isOpen: Boolean get() = stream.address() != 0L && !closed.get()

    /**
     * All five, and this is the difference the backend exists for: the graph
     * has a 64-bit float and the PulseAudio protocol has none.
     */
    override val acceptedEncodings: Set<PcmEncoding> get() = PcmEncoding.entries.toSet()

    /**
     * The channel count, the encoding, and whether the graph has a name for
     * every position the layout claims.
     *
     * Twenty-six of the thirty-six, against the compatibility layer's eighteen.
     * A layout naming one of the other ten is refused rather than placed as a
     * neighbour, and the message says to send the same audio with an
     * unspecified layout instead.
     *
     * Except at two channels and below, where nothing is refused: there is
     * nothing to place and every platform agrees, so `binaural` and `downmix`
     * open and travel as a bare count. That is the rule
     * [dev.hivens.libsound.Capability.CHANNEL_PLACEMENT] states, and it is what
     * lets those two through on every backend here.
     */
    override fun accepts(format: AudioFormat): Boolean =
        format.channels <= SpaAbi.MAX_CHANNELS &&
            (
                !format.layout.isSpecified ||
                    format.channels <= UNIVERSAL_CHANNELS ||
                    SpaPod.positionsOf(format.layout) != null
                )

    override fun open(format: AudioFormat) {
        if (closed.get()) throw AudioException("sink is closed")
        refuseUnacceptable(format)
        disconnectStream()
        // Cleared before anything is attempted rather than replaced after it
        // succeeded. An open that throws half way leaves nothing open, and a
        // consumer walking down a ladder of encodings reads isOpen and format
        // between the rungs.
        openFormat = null

        frameBytes = format.bytesPerFrame
        silence = SampleVolume.silenceOf(format.encoding)
        val depthFrames = format.framesFor(config.targetNanos)
            .coerceAtLeast(MIN_RING_FRAMES.toLong())
        // The old ring goes with the old stream: nothing drains it any more, so
        // a producer parked on it would stay parked through a reopen that
        // looked to everyone else like a fresh start.
        ring?.close()
        ring = PcmRingBuffer((depthFrames * frameBytes).toInt(), frameBytes)
        scratch = ByteArray(MAX_FRAMES_PER_PERIOD * frameBytes)
        framesRendered.set(0)
        underruns.set(0)
        highWater.set(0)
        // A reopen replaces the stream, so the node this was counting for is
        // gone and the next state change names the new one.
        nodeId = SpaAbi.ID_ANY
        fed = false
        endedBecause = null
        if (group != null && stopWatching == null) stopWatching = registry?.onChanged(::settleOnceLinked)

        // Everything past here can fail, and a sink that failed to open is a
        // sink that is not open: the stream goes and the format stays null, so
        // isOpen answers false and write refuses rather than parking on a ring
        // nothing will ever drain.
        runCatching {
            connect(format)
            awaitReady()
            loop.locked {
                requireStillOpening()
                openFormat = format
            }
            // The link may have been reported before this stream knew its node.
            if (group != null) volumes.later(::settleOnceLinked)
            // The contract's first rule: open starts the device. A consumer
            // that wants silence stops immediately after.
            start()
        }.onFailure { failure ->
            openFormat = null
            disconnectStream()
            ring?.close()
            throw failure as? AudioException ?: AudioException("open failed: ${failure.message}", failure)
        }
        // No "by count" case to report: refuseUnacceptable above has already
        // thrown for every layout this would not honour.
        log.info("stream open: {} ring={} frames, layout {}", format, depthFrames, format.layout)
    }

    /**
     * Ends an open that has nothing left to wait for.
     *
     * Under the loop lock, which a close destroys the stream under and which
     * the server's end of it is announced under, so the answer holds until the
     * lock is given up.
     */
    private fun requireStillOpening() {
        if (closed.get()) throw AudioException("sink is closed")
        endedBecause?.let { throw AudioException("the server ended the stream: $it") }
    }

    /** Makes the stream, hands it to the graph and publishes it. */
    private fun connect(format: AudioFormat) {
        Arena.ofConfined().use { setup ->
            val params = setup.allocate(ValueLayout.ADDRESS, 1)
            val pod = SpaPod.audioFormat(format, SpaAbi.PARAM_ENUM_FORMAT)
            val podSegment = setup.allocate(pod.size.toLong(), SpaAbi.POD_ALIGN.toLong())
            MemorySegment.copy(pod, 0, podSegment, ValueLayout.JAVA_BYTE, 0L, pod.size)
            params.setAtIndex(ValueLayout.ADDRESS, 0, podSegment)

            loop.locked {
                // A close that ran since the first line of the open found no
                // stream to end and has freed the callbacks this one would be
                // given.
                requireStillOpening()
                ownStream.plays(ownName)
                val name = setup.allocateFrom(config.applicationName)
                val callbacks = events
                // Made last, because nothing here frees them:
                // pw_stream_new_simple takes the properties whether or not it
                // succeeds, and anything that threw in between would leave them.
                val props = properties(setup, format)
                val created = lib.handle("pw_stream_new_simple")
                    .invokeExact(loop.loop, name, props, callbacks, MemorySegment.NULL) as MemorySegment
                if (created.address() == 0L) throw AudioException("pw_stream_new_simple failed")

                val flags = SpaAbi.STREAM_FLAG_AUTOCONNECT or
                    SpaAbi.STREAM_FLAG_MAP_BUFFERS or
                    // Started inactive and activated below, so the graph cannot
                    // pull from an empty ring before the first write. The same
                    // reason the libpulse sink connects corked.
                    SpaAbi.STREAM_FLAG_INACTIVE
                val rc = lib.handle("pw_stream_connect").invokeExact(
                    created, SpaAbi.DIRECTION_OUTPUT, SpaAbi.ID_ANY, flags, params, 1,
                ) as Int
                if (rc < 0) {
                    lib.handle("pw_stream_destroy").invokeExact(created) as Unit
                    throw AudioException("pw_stream_connect = $rc")
                }
                // Published here rather than after the lock is given up, which
                // is what this field's own rule says and what the state-changed
                // callback relies on. Assigned outside, two things went wrong:
                // a state change dispatched in the gap read a null stream and
                // lost the node id for good, and a close arriving in the gap
                // found nothing to disconnect, freed the arena holding the
                // upcall stubs, and left a live stream calling into it.
                stream = created
                volumeOwed = true
                linkedSync = null
                opening++
                channelVolumes = null
                streamMuted = false
                channelCount = format.channels
                complaint = null
                group?.join(this)
            }
        }
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        val format = openFormat ?: throw AudioException("write before open")
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "range $offset..${offset + length} outside array of ${data.size}"
        }
        require(length % format.bytesPerFrame == 0) {
            "length ($length) must be a whole number of frames (${format.bytesPerFrame})"
        }
        if (config.realtime) promoteThisThread()
        val current = ring ?: throw AudioException("write on a closed sink")
        // From here the device running dry is the consumer falling behind
        // rather than the consumer not having started.
        fed = true
        // The pacing point, and it holds no lock of ours: the ring parks on its
        // own condition, so reading the playhead while this is parked costs
        // nothing, which is what the contract asks for.
        if (!current.writeFully(data, offset, length)) {
            throw AudioException(
                endedBecause?.let { "the server ended the stream: $it" } ?: "sink closed while writing",
            )
        }
    }

    override fun start() {
        setActive(true)
    }

    override fun stop() {
        setActive(false)
    }

    override fun flush() {
        // Ours first, then the graph's. What is in the ring belongs to the old
        // position as much as what the graph is holding.
        ring?.clear()
        loop.locked {
            val current = stream
            if (current.address() == 0L) return@locked
            runCatching { lib.handle("pw_stream_flush").invokeExact(current, false) as Int }
                .onFailure { log.debug("stream flush threw: {}", it.message) }
        }
    }

    override fun framePosition(): Long = framesRendered.get()

    /**
     * What is queued here plus the graph's own share, which is the whole path.
     *
     * `pw_time.delay` is what the graph adds behind this node, in the rate its
     * own fraction gives rather than in nanoseconds, and `queued` is what this
     * client handed over and has not had played. The ring is added because it
     * is ours and neither field knows about it.
     */
    override fun latencyNanos(): Long {
        val format = openFormat ?: return 0L
        val buffered = ring?.available() ?: 0
        val ours = format.nanosFor((buffered / format.bytesPerFrame).toLong())
        return ours + loop.locked {
            val current = stream
            if (current.address() == 0L) return@locked 0L
            Arena.ofConfined().use { call ->
                val time = call.allocate(SpaAbi.TIME_SIZE, 8)
                val rc = lib.handle("pw_stream_get_time_n")
                    .invokeExact(current, time, SpaAbi.TIME_SIZE) as Int
                if (rc < 0) return@use 0L
                graphNanos(time, format)
            }
        }
    }

    /**
     * What the ring has room for, which is exactly where a write parks when it
     * has none.
     *
     * The whole of the ring once the server has ended the stream. The question
     * is whether a write would wait, and one on an ended stream throws at once,
     * however long it is. A consumer that writes only what it is told there is
     * room for learns of the end by that write and by nothing else, so a zero
     * here would send it away for good. The whole ring rather than one frame,
     * for a consumer that holds out for room for a block of its own.
     */
    override fun writableFrames(): Long {
        // The flag and the format as well as the ring: close() closes the ring
        // to free a parked producer and leaves the reference standing, and a
        // closed ring still reports its whole capacity as free.
        if (closed.get() || openFormat == null) return 0L
        val current = ring ?: return 0L
        val bytes = frameBytes
        return when {
            bytes <= 0 -> 0L
            endedBecause != null -> (current.capacityBytes / bytes).toLong()
            current.isClosed() -> 0L
            else -> (current.free() / bytes).toLong()
        }
    }

    /**
     * The graph's share of the path, in nanoseconds.
     *
     * Three segments, in two different units, and adding them as one number was
     * wrong. The header draws the path as `queued`, then `buffered`, then
     * `delay`, and says of the rate field that it is "the rate of ticks and
     * delay". So only `delay` is in the graph's units.
     *
     * `queued` is the sum of the `size` fields of the buffers this client has
     * handed over, and this client writes frames of its own format into that
     * field, so it is in the stream's frames. `buffered` is documented as
     * frames held in the resampler, which sits on the stream's side of the rate
     * change. Both are converted at the stream's rate and only `delay` at the
     * graph's.
     *
     * A stream at 48 kHz on a graph at 44.1 is where the difference shows, and
     * that is the ordinary case this library exists to stop mattering rather
     * than an exotic one.
     */
    private fun graphNanos(time: MemorySegment, format: AudioFormat): Long {
        val queued = time.get(ValueLayout.JAVA_LONG, SpaAbi.TIME_QUEUED)
        val buffered = time.get(ValueLayout.JAVA_LONG, SpaAbi.TIME_BUFFERED)
        val ours = format.nanosFor(maxOf(queued, 0L) + maxOf(buffered, 0L))
        return ours + delayNanos(time)
    }

    /**
     * `pw_time.delay`, in nanoseconds, at the rate the same struct reports.
     *
     * Negative is a documented value rather than an error, and it means the
     * stream is asked for late rather than early. Zero here is the honest
     * answer where the graph has not yet decided a rate, because a delay
     * converted at the stream's rate instead would be a number invented from
     * the wrong clock.
     */
    private fun delayNanos(time: MemorySegment): Long {
        val delay = time.get(ValueLayout.JAVA_LONG, SpaAbi.TIME_DELAY)
        if (delay <= 0) return 0L
        val num = time.get(ValueLayout.JAVA_INT, SpaAbi.TIME_RATE_NUM)
        val denom = time.get(ValueLayout.JAVA_INT, SpaAbi.TIME_RATE_DENOM)
        if (num <= 0 || denom <= 0) return 0L
        // Split so the multiplication cannot overflow, the same correction the
        // frame arithmetic in AudioFormat carries.
        val whole = delay / denom
        val remainder = delay % denom
        return (whole * num * AudioFormat.NANOS_PER_SECOND) +
            (remainder * num * AudioFormat.NANOS_PER_SECOND / denom)
    }

    /**
     * Both ways this stream leaves a gap, added together.
     *
     * One is a cycle where the graph asked for audio and the ring had less than
     * it wanted, counted inside the process callback. The other is a cycle this
     * node did not finish in time, which that callback cannot count because a
     * callback that ran late or did not run increments nothing. Measured
     * against a graph on a 2.67 ms quantum with a thread allocating hard
     * alongside: the daemon recorded 112 missed cycles for this node in twenty
     * seconds while the first number stayed at zero, because whenever the
     * callback did run the ring had audio for it.
     *
     * The second comes from the graph's own account of each cycle, which the
     * daemon publishes through the profiler object it loads in its shipped
     * configuration and which is where `pw-top` reads its error column. A graph
     * whose daemon does not load it contributes nothing here, which leaves this
     * where it was rather than making it wrong.
     *
     * Nothing is subtracted for a baseline. The graph counts against the node,
     * a node lasts exactly as long as the stream that made it, and an open
     * makes a new one.
     */
    override fun underrunCount(): Long =
        // Clamped upward, because the contract promises monotonic within one
        // open and the graph's half can fall: the profiler can leave the graph,
        // and the node this counts for can be removed while this sink is still
        // open. A count that went backwards would read to a consumer as a
        // latency profile becoming safe.
        highWater.updateAndGet { seen -> maxOf(seen, underruns.get() + missedCycles()) }

    /** What the graph says this stream's node missed, or zero where it cannot say. */
    private fun missedCycles(): Long {
        val node = nodeId
        if (node == SpaAbi.ID_ANY) return 0L
        return registry?.missedCycles(node) ?: 0L
    }

    /**
     * The stream's own volume, at the system level, which is what
     * [Capability.STREAM_VOLUME] means.
     *
     * A node carries two volumes and plays at the product of them. The desktop's
     * mixers move the one that has a value for each channel, and that is a
     * group's slider. A sink in no group sets the single one instead, which
     * leaves the slider alone: the session manager remembers one slider for the
     * application, and two streams that both moved it would hand each other
     * their volumes at every open.
     */
    override fun setVolume(volume: Float) {
        val wanted = volume.coerceIn(0f, 1f)
        loop.locked {
            if (group != null) {
                group.set(wanted)
            } else {
                volumeValue = wanted
                sendOwnVolume()
            }
        }
    }

    override fun volume(): Float = if (group != null) group.volume ?: 1f else volumeValue

    override fun onVolumeChanged(handler: (Float) -> Unit): () -> Unit = volumeHandlers.addVolume(handler)

    /**
     * The mute of the group's slider, or silence in the samples of a sink in no
     * group, from the next period on.
     *
     * The graph hears nothing of the second. The session manager remembers the
     * mute of a node and its single volume alike, and WirePlumber up to 0.5.14
     * files both by the role before the application, so either would start the
     * next player of the same kind of sound silent. The single volume would do
     * it with the slider at full, and nobody could see why.
     */
    override fun setMuted(muted: Boolean) {
        if (group != null) loop.locked { group.setMuted(muted) } else mutedValue = muted
    }

    override fun isMuted(): Boolean = if (group != null) group.muted ?: false else mutedValue

    override fun onMutedChanged(handler: (Boolean) -> Unit): () -> Unit = volumeHandlers.addMute(handler)

    private fun sendOwnVolume() = sendControl(SpaAbi.PROP_VOLUME, volumeValue)

    /** Under the loop lock. A stream that is not running yet is brought there when it is. */
    override fun play(volume: Float) {
        if (!volumeOwed) sendSlider(volume)
    }

    /** On the terms of [play]. */
    override fun mute(muted: Boolean) {
        if (!volumeOwed && streamMuted != muted) sendControl(SpaAbi.PROP_MUTE, if (muted) 1f else 0f)
    }

    /** The other stream channel for channel, so that its balance comes along. */
    override fun follow(volume: Float, leader: GroupVolume.Member) {
        if (volumeOwed) return
        val theirs = (leader as? PipeWireSink)?.channelVolumes
        if (theirs != null && theirs.size == channelCount) {
            sendControl(SpaAbi.PROP_CHANNEL_VOLUMES, *theirs)
        } else {
            sendSlider(volume)
        }
    }

    override fun moved(volume: Float) = volumeHandlers.tellVolume(volume)

    override fun muteChanged(muted: Boolean) = volumeHandlers.tellMute(muted)

    private fun settleOwedVolume() {
        if (!volumeOwed) return
        volumeOwed = false
        settleVolume()
    }

    /**
     * The first moment a volume sent to this stream holds: see [volumeOwed].
     *
     * The single volume goes to full for a group. It multiplies with the slider
     * and no mixer shows it, and the session manager may have put back one that
     * a stream in no group had left there.
     */
    private fun settleVolume() {
        if (group == null) return sendOwnVolume()
        sendControl(SpaAbi.PROP_VOLUME, 1f)
        val wanted = group.volume
        if (wanted != null) sendSlider(wanted) else hearSlider(group)
        val wantedMute = group.muted
        if (wantedMute != null) mute(wantedMute) else group.foundMuted(streamMuted, this)
    }

    /**
     * Settles a stream in a group that does not run yet, for every change of the
     * graph and on a thread of ours.
     *
     * The session manager puts back what it remembers before it links a stream,
     * running or not, so past the link a slider moves by somebody's hand. The
     * link is seen on another connection than the volumes come over. A sync on
     * this one, sent once the link is known, is answered behind all of them.
     */
    private fun settleOnceLinked() {
        if (!volumeOwed) return
        ignoringFailure {
            var asked = 0
            val node = loop.locked {
                asked = opening
                nodeId
            }
            if (node == SpaAbi.ID_ANY || registry?.isLinked(node) != true) return
            // A backend that closes waits only so long for the round trip in
            // that, and the loop may be gone by the time it is over.
            if (closed.get()) return
            loop.locked {
                if (volumeOwed && linkedSync == null && opening == asked) linkedSync = syncStream()
            }
        }
    }

    /** Under the loop lock. Every open is a connection of its own, so each is listened to anew. */
    private fun syncStream(): Int? {
        val current = stream
        if (current.address() == 0L) return null
        val core = lib.handle("pw_stream_get_core").invokeExact(current) as MemorySegment
        if (core.address() == 0L) return null
        coreHook.fill(0)
        lib.handle("pw_proxy_add_object_listener")
            .invokeExact(core, coreHook, coreEvents, MemorySegment.NULL) as Unit
        return PipeWireRegistry.sync(core)
    }

    /**
     * Moves the slider the desktop's mixers show, with the balance a person gave
     * the stream.
     *
     * One past full counts as full, so a person who turned the stream up past
     * 100 percent keeps that over the next open.
     */
    private fun sendSlider(volume: Float) {
        val shape = (balance ?: channelVolumes)?.takeIf { it.size == channelCount && it.max() > 0f }
        val next = when {
            shape == null -> FloatArray(channelCount) { volume }
            GroupVolume.isSame(shape.max().coerceAtMost(1f), volume) -> shape
            else -> shape.max().let { loudest -> FloatArray(channelCount) { shape[it] / loudest * volume } }
        }
        if (!next.contentEquals(channelVolumes)) sendControl(SpaAbi.PROP_CHANNEL_VOLUMES, *next)
    }

    /**
     * Takes the slider where somebody else has put it.
     *
     * A volume remembered for another number of channels is played at its
     * average, which the graph does without saying so.
     */
    private fun hearSlider(group: GroupVolume) {
        val said = channelVolumes ?: return
        val now = if (said.size == channelCount) said else FloatArray(channelCount) { said.average().toFloat() }
        channelVolumes = now
        if (now.max() > 0f) balance = now
        group.moved(now.max().coerceIn(0f, 1f), this)
    }

    /**
     * Hands a control to the stream. Under the loop lock.
     *
     * `pw_stream_set_control` is the one variadic call in this binding, and it
     * takes a control and then the zero that ends the list.
     */
    private fun sendControl(id: Int, vararg values: Float) {
        val current = stream
        if (current.address() == 0L) return
        sending = true
        runCatching {
            Arena.ofConfined().use { call ->
                val native = call.allocateFrom(ValueLayout.JAVA_FLOAT, *values)
                lib.setControl.invokeExact(current, id, values.size, native, 0) as Int
            }
        }.onFailure { log.debug("set_control({}) threw: {}", id, it.message) }
        sending = false
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Free a producer parked in write() first: the thread that could rescue
        // it is never the producer itself.
        ring?.close()
        stopWatching?.invoke()
        disconnectStream()
        ownStream.end()
        volumeHandlers.clear()
        openFormat = null
        // The id goes with the stream that had it. Left standing, a read after
        // close would eventually name whatever node took that id next, and the
        // graph recycles them.
        nodeId = SpaAbi.ID_ANY
        renderFailure?.let { log.warn("the process callback failed at least once: {}", it) }
        // Only here. The stream is destroyed, so no callback can be in flight
        // and nothing native still holds a pointer into this arena.
        ignoringFailure { stubArena.close() }
    }

    /**
     * Ask for real-time priority for the thread that writes, once per thread.
     *
     * Off unless the config asked, because the limit is process wide and not
     * something a library takes on behalf of a caller that did not. Done at the
     * call rather than at open because the contract's pacing puts the deadline
     * on whichever thread writes, and that is not necessarily the one that
     * opened.
     *
     * Failure is not fatal and not silent: the reason goes out once, and
     * [Capability.REALTIME_THREAD] stays absent, so a settings screen can say
     * why the lowest profile is not on offer instead of letting somebody pick
     * one that crackles.
     */
    private fun promoteThisThread() {
        if (promotionAttempted.get()) return
        promotionAttempted.set(true)
        val refusal = RealtimeThreads.promoteCurrentThread()
        if (refusal == null) {
            realtimeGranted = true
            log.info("the writer thread runs at real-time priority")
        } else if (realtimeRefusalLogged.compareAndSet(false, true)) {
            log.info(
                "no real-time priority for the writer thread ({}); the lowest latency profiles will " +
                    "underrun under load",
                refusal,
            )
        }
    }

    // -- the callbacks, on the graph's own thread -----------------------------

    // Public rather than internal although nothing outside calls them: Kotlin
    // mangles an internal function's name and findVirtual looks up what is
    // written, so the mangled lookup fails and the sink reports no graph on a
    // machine that has one.

    /**
     * Fill one period. On the graph's thread, and it does the least it can.
     */
    fun onProcess(unusedData: MemorySegment) {
        try {
            val current = stream
            if (current.address() == 0L) return
            val buffer = lib.handle("pw_stream_dequeue_buffer").invokeExact(current) as MemorySegment
            if (buffer.address() == 0L) return
            try {
                fill(buffer)
            } finally {
                // Every dequeue owes a queue. Skipping one on an error path
                // costs the graph a buffer for the life of the stream.
                lib.handle("pw_stream_queue_buffer").invokeExact(current, buffer) as Int
            }
        } catch (e: Throwable) {
            // A throw crossing an upcall boundary is undefined, and nothing
            // here is worth risking that for.
            renderFailure = e.message
        }
    }

    private fun fill(pwBuffer: MemorySegment) {
        val head = pwBuffer.reinterpret(SpaAbi.PW_BUFFER_HEAD)
        val spaBuffer = head.get(ValueLayout.ADDRESS, SpaAbi.PW_BUFFER_BUFFER)
        if (spaBuffer.address() == 0L) return
        val buffers = spaBuffer.reinterpret(SpaAbi.SPA_BUFFER_HEAD)
        if (buffers.get(ValueLayout.JAVA_INT, SpaAbi.SPA_BUFFER_N_DATAS) < 1) return
        val datas = buffers.get(ValueLayout.ADDRESS, SpaAbi.SPA_BUFFER_DATAS)
        if (datas.address() == 0L) return

        // The format asked for is interleaved, so one data is what comes back.
        val data = datas.reinterpret(SpaAbi.SPA_DATA_SIZE)
        val target = data.get(ValueLayout.ADDRESS, SpaAbi.SPA_DATA_DATA)
        val capacity = data.get(ValueLayout.JAVA_INT, SpaAbi.SPA_DATA_MAXSIZE)
        val chunk = data.get(ValueLayout.ADDRESS, SpaAbi.SPA_DATA_CHUNK)
        if (target.address() == 0L || chunk.address() == 0L || capacity <= 0) return

        val bytesPerFrame = frameBytes
        val source = ring
        if (source == null || bytesPerFrame <= 0) return
        // What the graph asked for where it said, and the whole buffer where it
        // did not. Both are clamped to the scratch, which is sized at open.
        val requested = head.get(ValueLayout.JAVA_LONG, SpaAbi.PW_BUFFER_REQUESTED)
        val wantedBytes = if (requested > 0) requested * bytesPerFrame else capacity.toLong()
        var wanted = minOf(wantedBytes, capacity.toLong(), scratch.size.toLong()).toInt()
        wanted -= wanted % bytesPerFrame
        if (wanted <= 0) return

        val real = source.read(scratch, 0, wanted)
        // The ring makes up a shortfall with zeros, and in unsigned samples a
        // zero is as far from silence as they go.
        if (mutedValue) scratch.fill(silence, 0, wanted) else if (real < wanted) scratch.fill(silence, real, wanted)
        val period = target.reinterpret(wanted.toLong())
        MemorySegment.copy(scratch, 0, period, ValueLayout.JAVA_BYTE, 0L, wanted)
        openFormat?.let { ownStream.turnDown(period, wanted.toLong(), it) }

        val chunkHead = chunk.reinterpret(SpaAbi.SPA_CHUNK_SIZE)
        chunkHead.set(ValueLayout.JAVA_INT, SpaAbi.SPA_CHUNK_OFFSET, 0)
        chunkHead.set(ValueLayout.JAVA_INT, SpaAbi.SPA_CHUNK_LENGTH, wanted)
        chunkHead.set(ValueLayout.JAVA_INT, SpaAbi.SPA_CHUNK_STRIDE, bytesPerFrame)
        head.set(ValueLayout.JAVA_LONG, SpaAbi.PW_BUFFER_SIZE, (wanted / bytesPerFrame).toLong())

        if (real > 0) framesRendered.addAndGet((real / bytesPerFrame).toLong())
        // A short read is the graph asking for audio nobody had ready. One
        // atomic increment, which is what this may cost on this thread. Not
        // counted before the first write, where a dry ring is the ordinary
        // state of a sink that has been opened and not yet fed.
        if (real < wanted && fed) underruns.incrementAndGet()
    }

    /**
     * Wakes whoever is waiting for the stream to reach a state, and a writer
     * whose stream the server has ended.
     */
    fun onStateChanged(
        unusedData: MemorySegment,
        unusedOld: Int,
        state: Int,
        error: MemorySegment,
    ) {
        ignoringFailure {
            // On the loop's own thread with its lock held, which is the only
            // place the stream pointer may be read, and by the time a state has
            // changed at all the node it asks about exists.
            if (nodeId == SpaAbi.ID_ANY) {
                val current = stream
                if (current.address() != 0L) {
                    nodeId = lib.handle("pw_stream_get_node_id").invokeExact(current) as Int
                }
            }
            if (state == SpaAbi.STREAM_STATE_STREAMING) settleOwedVolume()
            when (state) {
                SpaAbi.STREAM_STATE_ERROR -> complaint = error.readCString()
                SpaAbi.STREAM_STATE_STREAMING -> complaint = null
                // The server's doing and never ours: a disconnect here takes
                // the pointer away before the library announces this state.
                SpaAbi.STREAM_STATE_UNCONNECTED -> if (stream.address() != 0L) {
                    endedBecause = error.readCString() ?: complaint ?: "it gave no reason"
                    // The node is off the graph, and the graph gives its id to
                    // the next one.
                    nodeId = SpaAbi.ID_ANY
                    ring?.close()
                }
            }
            loop.signal()
        }
    }

    /** The answer to the sync of [settleOnceLinked], and to nothing else that is asked over this connection. */
    fun onCoreDone(unusedData: MemorySegment, id: Int, seq: Int) {
        ignoringFailure { if (id == SpaAbi.ID_CORE && seq == linkedSync) settleOwedVolume() }
    }

    /**
     * The graph saying what a control of this stream is at.
     *
     * Until the volume is settled this is the session manager putting back what
     * it remembers, and [settleVolume] decides what to make of it. After that it
     * is a person at the slider.
     */
    fun onControlInfo(unusedData: MemorySegment, id: Int, control: MemorySegment) {
        ignoringFailure {
            if (group == null || control.address() == 0L) return@ignoringFailure
            when (id) {
                SpaAbi.PROP_CHANNEL_VOLUMES -> valuesOf(control)?.let { said ->
                    channelVolumes = said
                    if (!volumeOwed) {
                        if (said.max() > 0f) balance = said
                        if (!sending) hearSlider(group)
                    }
                }
                SpaAbi.PROP_MUTE -> valuesOf(control)?.let { said ->
                    // A switch crosses as a number, as it does on the way out.
                    streamMuted = said[0] >= 0.5f
                    if (!volumeOwed && !sending) group.foundMuted(streamMuted, this)
                }
            }
        }
    }

    private fun valuesOf(control: MemorySegment): FloatArray? {
        val head = control.reinterpret(SpaAbi.STREAM_CONTROL_SIZE)
        val count = head.get(ValueLayout.JAVA_INT, SpaAbi.STREAM_CONTROL_N_VALUES)
        val values = head.get(ValueLayout.ADDRESS, SpaAbi.STREAM_CONTROL_VALUES)
        if (count !in 1..SpaAbi.MAX_CHANNELS || values.address() == 0L) return null
        return values.reinterpret(count * ValueLayout.JAVA_FLOAT.byteSize()).toArray(ValueLayout.JAVA_FLOAT)
    }

    /** Bound and deliberately empty: the format this stream asked for is the one it takes. */
    fun onParamChanged(unusedData: MemorySegment, unusedId: Int, unusedParam: MemorySegment) = Unit

    // -- internals ------------------------------------------------------------

    /**
     * The events struct, which the library calls through and therefore has to
     * be exactly the right size with every slot accounted for.
     *
     * Four are ours and seven are null. A short struct would leave the loop
     * calling through whatever follows the allocation, which is why the size
     * comes from the oracle rather than from counting the fields that matter.
     */
    private val events: MemorySegment by lazy {
        val linker = Linker.nativeLinker()
        val lookup = MethodHandles.lookup()
        val addr = ValueLayout.ADDRESS
        val i32 = ValueLayout.JAVA_INT

        val struct = stubArena.allocate(SpaAbi.STREAM_EVENTS_SIZE, 8)
        struct.fill(0)
        struct.set(ValueLayout.JAVA_INT, SpaAbi.STREAM_EVENTS_VERSION, SpaAbi.VERSION_STREAM_EVENTS)
        struct.set(
            addr, SpaAbi.STREAM_EVENTS_PROCESS,
            PipeWireShapes.SINK_PROCESS.stub(this, stubArena),
        )
        struct.set(
            addr, SpaAbi.STREAM_EVENTS_STATE_CHANGED,
            PipeWireShapes.SINK_STATE_CHANGED.stub(this, stubArena),
        )
        struct.set(
            addr, SpaAbi.STREAM_EVENTS_PARAM_CHANGED,
            PipeWireShapes.SINK_PARAM_CHANGED.stub(this, stubArena),
        )
        struct.set(
            addr, SpaAbi.STREAM_EVENTS_CONTROL_INFO,
            PipeWireShapes.SINK_CONTROL_INFO.stub(this, stubArena),
        )
        struct
    }

    private val coreEvents: MemorySegment by lazy {
        stubArena.allocate(SpaAbi.CORE_EVENTS_SIZE, 8).fill(0).also {
            it.set(ValueLayout.JAVA_INT, SpaAbi.CORE_EVENTS_VERSION, SpaAbi.VERSION_CORE_EVENTS)
            it.set(
                ValueLayout.ADDRESS, SpaAbi.CORE_EVENTS_DONE,
                PipeWireShapes.SINK_CORE_DONE.stub(this, stubArena),
            )
        }
    }

    /** One for every open in turn, since the connection it was on is gone by the next. */
    private val coreHook: MemorySegment by lazy { stubArena.allocate(SpaAbi.HOOK_SIZE, 8) }

    /**
     * The node's identity and what it asks the graph for, as a `spa_dict`.
     *
     * A dict rather than `pw_properties_new`, which is variadic: a Panama
     * downcall to a variadic function needs a descriptor per call shape, and
     * this needs none.
     */
    private fun properties(setup: Arena, format: AudioFormat): MemorySegment {
        val entries = buildList {
            add(SpaAbi.KEY_MEDIA_TYPE to "Audio")
            add(SpaAbi.KEY_MEDIA_CATEGORY to "Playback")
            // Not for a stream in a group. WirePlumber up to 0.5.14 files a
            // volume under the role before it looks at the application, and
            // every version does for a notification, so the slider of a group
            // would be that of every application that plays the same kind of
            // sound. Without a role the id below is what it goes by, and what
            // the stream is for goes under a name that only our mixers read.
            if (group == null) {
                add(SpaAbi.KEY_MEDIA_ROLE to config.mediaRole.wireName.replaceFirstChar { it.uppercase() })
            } else {
                add(OwnProperties.MEDIA_ROLE to config.mediaRole.wireName)
            }
            add(OwnProperties.STREAM_NAME to ownName)
            add(SpaAbi.KEY_APP_NAME to config.applicationName)
            // Both of these stay the application, deliberately. node.name is
            // the stable identity a target.object names and the graph's own
            // tooling follows, and node.description is what a graph viewer
            // labels the node with, where a track title nobody can attribute to
            // an application is worse than a name that never moves. The second
            // line of a mixer row is media.name and nothing else.
            add(SpaAbi.KEY_NODE_NAME to config.applicationName)
            add(SpaAbi.KEY_NODE_DESCRIPTION to config.applicationName)
            (config.mediaName ?: config.volumeGroup?.name)?.let { add(SpaAbi.KEY_MEDIA_NAME to it) }
            config.identityOfVolume?.let { add(SpaAbi.KEY_APP_ID to it) }
            config.iconName?.let { add(SpaAbi.KEY_APP_ICON_NAME to it) }
            // Which process this belongs to, which is how a mixer marks its
            // own rows.
            //
            // Set here because the graph does not set it for a stream: it
            // fills in the process binary, host and user by itself and leaves
            // the id out, measured by removing this line and watching our own
            // stream stop being recognised as ours. A node made through the
            // pulse compatibility layer carries it, because the shim copies the
            // client's whole property set onto the node.
            //
            // It goes to the local sound daemon, which already knows which
            // process connected to it, and no further.
            add(SpaAbi.KEY_APP_PROCESS_ID to ProcessHandle.current().pid().toString())
            // The lever the compatibility layer overwrites. A quantum in the
            // stream's own rate, which is what a node asks the graph for.
            add(SpaAbi.KEY_NODE_LATENCY to "${format.framesFor(config.targetNanos)}/${format.sampleRate}")
            add(SpaAbi.KEY_NODE_RATE to "1/${format.sampleRate}")
            // Where a consumer that already chose wants to be placed. One
            // property rather than a device name in a connect call.
            config.device?.let { add(SpaAbi.KEY_TARGET_OBJECT to it.value) }
        }
        val items = setup.allocate(SpaAbi.DICT_ITEM_SIZE * entries.size, 8)
        entries.forEachIndexed { index, (key, value) ->
            val at = SpaAbi.DICT_ITEM_SIZE * index
            items.set(ValueLayout.ADDRESS, at + SpaAbi.DICT_ITEM_KEY, setup.allocateFrom(key))
            items.set(ValueLayout.ADDRESS, at + SpaAbi.DICT_ITEM_VALUE, setup.allocateFrom(value))
        }
        val dict = setup.allocate(SpaAbi.DICT_SIZE, 8)
        dict.set(ValueLayout.JAVA_INT, SpaAbi.DICT_FLAGS, 0)
        dict.set(ValueLayout.JAVA_INT, SpaAbi.DICT_N_ITEMS, entries.size)
        dict.set(ValueLayout.ADDRESS, SpaAbi.DICT_ITEMS, items)
        return lib.handle("pw_properties_new_dict").invokeExact(dict) as MemorySegment
    }

    private fun setActive(active: Boolean) {
        loop.locked {
            val current = stream
            if (current.address() == 0L) return@locked
            runCatching { lib.handle("pw_stream_set_active").invokeExact(current, active) as Int }
                .onFailure { log.debug("set_active({}) threw: {}", active, it.message) }
            // Whoever is parked on the loop's own condition is woken to
            // re-read the state. A producer parked in write is not one of
            // them: it waits on the ring's condition, which this cannot reach
            // and does not try to. Stopping a full sink leaves that producer
            // parked until flush or close, which is what the contract promises
            // and no more.
            loop.signal()
        }
    }

    /**
     * Wait for the stream to leave CONNECTING, so a consumer that reads the
     * playhead straight after open is not asking a stream that has not been
     * placed yet.
     *
     * Bounded, because a graph that never answers is a graph this should report
     * rather than hang on.
     */
    private fun awaitReady() {
        val deadline = System.nanoTime() + READY_TIMEOUT_NANOS
        val timedOut = loop.locked {
            while (System.nanoTime() < deadline) {
                // Before the state, which reads the same for a stream the
                // server has ended as for one it has yet to take.
                requireStillOpening()
                // Re-read under the lock every time round. The wait below
                // releases it, and a close in that window destroys the stream:
                // a pointer taken before the loop would be read again after it
                // had been freed.
                val current = stream
                if (current.address() == 0L) return@locked false
                val state = Arena.ofConfined().use { call ->
                    lib.handle("pw_stream_get_state").invokeExact(current, call.allocate(ValueLayout.ADDRESS)) as Int
                }
                if (state == SpaAbi.STREAM_STATE_ERROR) throw AudioException("the stream went to error")
                if (state != SpaAbi.STREAM_STATE_CONNECTING && state != SpaAbi.STREAM_STATE_UNCONNECTED) {
                    return@locked false
                }
                // Bounded, because the unbounded sibling never returns on a
                // graph that stops changing the state: the deadline above is
                // only reached by waking up, and nothing is obliged to wake it.
                loop.awaitFor(READY_WAIT_SECONDS)
            }
            true
        }
        // Reported by failing, not by a line in a log. A consumer whose open
        // returned believes it has a stream, writes into it, and parks on a
        // ring that nothing drains, which is a worse way to learn the graph
        // never answered than an exception at the call it made.
        if (timedOut) {
            throw AudioException(
                "the stream did not leave connecting within ${READY_TIMEOUT_NANOS / 1_000_000} ms",
            )
        }
    }

    /**
     * Destroy the stream, with the claim and the destroy under one lock.
     *
     * The lock is what makes the pointer safe to use rather than merely safe to
     * swap. Everything that dereferences it reads the field inside the same
     * `loop.locked`, so a reader either finds it alive, in which case this waits
     * for the lock, or finds null. Claiming it under a monitor of our own and
     * destroying it under the loop's would leave a reader holding a pointer
     * across the window between the two, which is a read of freed memory inside
     * libpipewire and, through the volume control, a write.
     */
    private fun disconnectStream() {
        runCatching {
            loop.locked {
                val current = stream
                if (current.address() == 0L) return@locked
                stream = MemorySegment.NULL
                group?.leave(this)
                lib.handle("pw_stream_disconnect").invokeExact(current) as Int
                lib.handle("pw_stream_destroy").invokeExact(current) as Unit
            }
        }.onFailure { log.warn("stream teardown threw: {}", it.message) }
    }

    /** The refusal [accepts] promised, naming the position that could not be placed. */
    private fun refuseUnacceptable(format: AudioFormat) {
        if (accepts(format)) return
        if (format.channels > SpaAbi.MAX_CHANNELS) {
            throw AudioException(
                "the graph carries at most ${SpaAbi.MAX_CHANNELS} channels and this asks for ${format.channels}",
            )
        }
        val position = format.layout.positions.firstOrNull { SpaAbi.channelOf(it) == null }
        throw AudioException(
            "the graph has no channel position for $position in ${format.layout}; " +
                "send the same audio with an unspecified layout to take the graph's own ordering",
        )
    }

    private companion object {
        /** Below this every platform agrees, so there is nothing to place and nothing to refuse. */
        const val UNIVERSAL_CHANNELS = 2

        /**
         * A floor under the ring, so a short latency profile does not size it
         * below one period and turn every callback into an underrun.
         */
        const val MIN_RING_FRAMES = 4_096

        /**
         * The scratch the callback copies through. Generous: a period this long
         * is past anything a graph asks for, and the headroom costs one array
         * per open.
         */
        const val MAX_FRAMES_PER_PERIOD = 8_192

        const val READY_TIMEOUT_NANOS = 2_000_000_000L

        /** The bounded wait's own ceiling, past the deadline above so the deadline decides. */
        const val READY_WAIT_SECONDS = 3
    }
}
