package dev.hivens.libsound.audio.pulse

import dev.hivens.libsound.AudioCard
import dev.hivens.libsound.AudioStream
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.Capability
import dev.hivens.libsound.AudioDevice
import dev.hivens.libsound.CardId
import dev.hivens.libsound.ChannelLayout
import dev.hivens.libsound.DeviceId
import dev.hivens.libsound.Fade
import dev.hivens.libsound.Hush
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.StreamEvent
import dev.hivens.libsound.StreamId
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.OwnProperties
import dev.hivens.libsound.audio.OwnStreams
import dev.hivens.libsound.audio.StreamAnswer
import dev.hivens.libsound.audio.StreamChanges
import dev.hivens.libsound.audio.StreamMemory
import dev.hivens.libsound.audio.StreamReading
import dev.hivens.libsound.audio.StreamServer
import dev.hivens.libsound.audio.StreamThread
import dev.hivens.libsound.audio.StreamWrite
import dev.hivens.libsound.audio.heardOf
import dev.hivens.libsound.audio.ignoringFailure
import dev.hivens.libsound.audio.isSameVolume
import dev.hivens.libsound.audio.pauseFor
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Everyone else's streams, over the same libpulse the sink uses.
 *
 * `pa_context_get_sink_input_info_list` beside the `..._sink_info_list` the
 * output backend already binds: same callback shape, same introspection wait,
 * same subscription. Which is why this is not a separate artifact -- it shares
 * the native dependency, and a module boundary drawn by subject rather than by
 * dependency would buy a consumer nothing.
 *
 * ## What it puts back
 *
 * A sound server remembers what is set here, so this is the one surface in the
 * library that writes state outliving its process. Five things are recorded
 * against the value they replaced, each separately so that restoring one does
 * not undo another the user set meanwhile: a stream's volume and mute, a
 * device's volume and mute, the connector a device plays out of, and the
 * profile a card is on. [close] restores whatever is still outstanding. What
 * concerns devices and cards is [PulseDeviceUndo]'s to keep, and what concerns
 * streams is [StreamChanges]'s.
 *
 * PulseAudio has an extension that reads and writes what it remembers for an
 * application with no stream open. It is not used. Only PulseAudio itself has
 * it for every application, where pipewire-pulse passes on the notifications
 * alone, and an entry is written whole, the device somebody pinned the
 * application to included.
 *
 * The last two are the ones worth stating plainly, because they are the ones a
 * user cannot undo from a volume slider. A card left on a profile nobody chose
 * is a machine whose speakers have stopped working for reasons nothing on
 * screen explains. [setDefaultDevice] is the single exception and is documented
 * where it is declared: a default a user picked through a settings screen is a
 * decision rather than a change made on their behalf.
 *
 * That covers an orderly exit and not a crash, which is why a consumer whose
 * ducking is temporary should prefer the media role where the desktop honours
 * it: a role vanishes with the stream that asked for it, and none of the five
 * does.
 */
internal class PulseMixer private constructor(
    private val pulse: PulseContext,
    private val applicationName: String,
) : VolumeMixer {

    private val log = LoggerFactory.getLogger("libsound.Mixer")

    private val lib = pulse.lib

    /** One transcription of the device structs, shared with the backend. */
    private val reader = PulseDeviceReader(lib)

    private val closed = AtomicBoolean(false)

    private val listeners = CopyOnWriteArrayList<(StreamEvent) -> Unit>()

    /** What this process changed on streams, and how it goes back. */
    private val streamChanges = StreamChanges(PulseStreams(), StreamThread("libsound-mixer-volumes"))

    /** When each stream appeared that was not there before this mixer, see [isSettled]. */
    private val appearedAt = ConcurrentHashMap<PulseStreamHandle, Long>()

    /** When each of those was first seen on a device. */
    private val placedAt = ConcurrentHashMap<PulseStreamHandle, Long>()

    private val sinkNames = ConcurrentHashMap<Int, String>()

    /** The same, one facility along: a capture row names the source it reads. */
    private val sourceNames = ConcurrentHashMap<Int, String>()

    /**
     * Devices by name, as the last walk saw them.
     *
     * A DeviceId is a name and the server's setters take names, but the call to
     * make differs by facility and a cvolume has to carry the device's own
     * channel count. Both come from here rather than from a round trip per
     * control, which is also what makes a restore possible during close, when
     * enumeration answers empty by design.
     */
    private val deviceRows = ConcurrentHashMap<String, DeviceRow>()

    /** What this process changed on devices and cards, and the order it goes back in. */
    private val devices = PulseDeviceUndo(DeviceServer())

    /** Which streams have been here long enough for a silence to be somebody's choice. */
    private val silence = PulseSilence(System::nanoTime) { pauseFor(it) }

    /** Which device each stream was last seen on, so a meter knows where to listen. */
    private val lastDeviceIndexes = ConcurrentHashMap<PulseStreamHandle, Int>()

    /** Live meters, closed with the mixer so none outlives the connection. */
    private val meters = CopyOnWriteArrayList<PulseMeter>()

    @Volatile
    private var monitorName: String? = null

    /**
     * One round trip at a time.
     *
     * `pa_threaded_mainloop_wait` releases the mainloop lock while it waits, so
     * two threads issuing introspection at once would each collect into the
     * other's buffer and read the other's answer. That is a contended path
     * rather than a theoretical one: the subscription dispatcher enumerates on
     * every event, while a consumer may be enumerating for its own reasons.
     *
     * Always taken before the mainloop lock, never while holding it.
     */
    private val roundTrip = ReentrantLock()

    /** Whether the connection is gone, which is at the very end of a close. Under [roundTrip]. */
    private var isReleased = false

    /** Handlers never run on the mainloop thread. See PulseBackend for why. */
    private val dispatch = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "libsound-mixer-events").apply { isDaemon = true }
    }

    /** Subscription events not answered yet, oldest first. See [answerEvents]. */
    private val pendingEvents = ConcurrentLinkedQueue<PulseEventBatch.Event>()

    /** Whether an answer is already queued on [dispatch]. */
    private val drainScheduled = AtomicBoolean(false)

    /** Stream events queued for an answer since open, which a test sets the round trips against. */
    private val eventsTaken = AtomicLong(0)

    // Written on the mainloop thread by the upcalls, read by the thread holding
    // roundTrip that issued the call. The completion flags are volatile and are
    // written last, so the reader that sees a flag set also sees everything the
    // callback wrote before it -- the mainloop's own mutex is invisible to the
    // Java memory model and cannot be relied on for that edge.
    private val rows = mutableListOf<Row>()

    @Volatile
    private var rowsComplete = false

    /**
     * Which round trip the callbacks are answering.
     *
     * `awaitFlag` gives up on a deadline, but giving up does not cancel the
     * operation -- `pa_operation_unref` drops our reference and the server
     * finishes it anyway. Without this, the abandoned request's end-of-list
     * satisfied the *next* request's wait, and the caller got a half-collected
     * list that looked complete. The generation goes out as the callback's
     * userdata and comes back with every reply.
     *
     * Every round trip in this class carries it, not only the walk it was added
     * for. The guard was one callback wide for a while and the hazard was six:
     * a device list and a monitor lookup shared one flag between three
     * callbacks, and cards, control replies and a module load each had a wait a
     * stale reply could close. What that costs is never an exception. It is a
     * device list read as complete while half of it is missing, a meter that
     * does not open, or a setter reporting the previous call's answer.
     */
    private val generation = AtomicLong(0)

    @Volatile
    private var currentGeneration = 0L

    /**
     * Set by whichever of the three device callbacks ends the walk now waiting.
     *
     * One flag rather than three, which is safe for the reason it is safe to
     * share [rows]: [roundTrip] lets one round trip run at a time, and the
     * generation is what tells a live reply from a late one.
     */
    @Volatile
    private var deviceLookupComplete = false

    /** The last device any walk or lookup was answered with, which [deviceNow] reads. */
    @Volatile
    private var lastDeviceRow: DeviceRow? = null

    /** Why the last walk or lookup was refused, or zero where it was not. */
    @Volatile
    private var deviceLookupError = 0

    /**
     * Devices this process created, by the name they were given.
     *
     * The obligation that comes with them is stronger than the one that comes
     * with a volume: a virtual sink left behind after a crash is not quiet
     * audio a user can fix in their mixer, it is a device in their settings
     * that nothing owns and nothing will remove.
     */
    private val ownedModules = ConcurrentHashMap<String, Made>()

    /** The module that made a device, and the server's number for the device itself. */
    private class Made(val module: Int, val sink: Int)

    @Volatile
    private var loadedModuleIndex = PulseAbi.INVALID_INDEX

    @Volatile
    private var loadPending = false

    /** By the server's number for the card, which is how a device names the one it is on. */
    private val collectedCards = LinkedHashMap<Int, AudioCard>()

    @Volatile
    private var cardsComplete = false

    @Volatile
    private var controlPending = false

    private var controlSuccess = false

    /** Why the server refused the last control, or zero where it did not or never answered. */
    private var controlError = 0

    /** What [controlStream] waits for, under the mainloop lock. */
    private var streamControl: StreamControl? = null

    /**
     * One request about a stream, and what the server says to it.
     *
     * Waited for with a latch and not on the mainloop, which has no wait that
     * ends by itself. A request that nobody will answer would hold it for the
     * thirty seconds libpulse gives one.
     */
    private class StreamControl(private val token: Long) {

        @Volatile
        private var error = NO_ANSWER

        private val answered = CountDownLatch(1)

        /** False for the answer to something else. */
        fun take(token: Long, error: Int): Boolean {
            if (token != this.token) return false
            answer(error)
            return true
        }

        fun answer(error: Int) {
            this.error = error
            answered.countDown()
        }

        /** An error code, or zero where it was carried out. Also on an interrupted thread, as a close may be. */
        fun await(): Int {
            val deadline = System.nanoTime() + INTROSPECT_TIMEOUT_NANOS
            var isInterrupted = false
            while (true) {
                try {
                    answered.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                    break
                } catch (_: InterruptedException) {
                    isInterrupted = true
                }
            }
            if (isInterrupted) Thread.currentThread().interrupt()
            return error
        }
    }

    /**
     * The connection that volumes and mutes of streams go out on, opened for the
     * first of them. Under the lock of [streamChanges].
     *
     * Never the one everything else is asked over. pipewire-pulse speaks to the
     * graph over one connection for each client, and the graph reads nothing
     * more from it until the process that the last write went to has answered. A
     * stopped one never does, and this mixer would list no new stream and change
     * no device from there on.
     */
    private var writer: PulseMixer? = null

    private lateinit var sinkInputStub: MemorySegment
    private lateinit var sourceOutputStub: MemorySegment
    private lateinit var sinkStub: MemorySegment
    private lateinit var sourceStub: MemorySegment
    private lateinit var cardStub: MemorySegment
    private lateinit var moduleIndexStub: MemorySegment
    private lateinit var subscribeStub: MemorySegment
    private lateinit var successStub: MemorySegment
    private lateinit var monitorStub: MemorySegment

    override val capabilities: Capabilities = Capabilities.of(
        Capability.STREAM_ENUMERATION,
        Capability.STREAM_CONTROL,
        Capability.STREAM_ROUTING,
        Capability.STREAM_METERING,
        // The capture half, which is the same three questions asked of the
        // other facility. Metering is deliberately not among them: see [meter].
        Capability.CAPTURE_ENUMERATION,
        Capability.CAPTURE_CONTROL,
        Capability.CAPTURE_ROUTING,
        // The devices themselves, which is the other half of a mixer: one
        // application quieted, and the speaker everything plays through.
        Capability.DEVICE_VOLUME,
        Capability.DEVICE_PROFILES,
        Capability.VIRTUAL_DEVICES,
    )

    override val isOpen: Boolean get() = !closed.get()

    override fun streams(): List<AudioStream> =
        if (closed.get()) emptyList() else rowsNow().orEmpty().map { it.toStream() }

    /**
     * Both facilities, in one list, or null where the server did not answer.
     *
     * Two round trips rather than one, because the server has two lists and no
     * call that answers both. They are taken under the same lock so that a
     * consumer cannot see half of a change, and the rows carry
     * [AudioStream.direction] so that a panel drawing one half can filter.
     */
    private fun rowsNow(): List<Row>? {
        val collected = roundTrip.withLock {
            if (isReleased) return null
            val playback = walk("pa_context_get_sink_input_info_list", sinkInputStub) ?: return null
            val capture = walk("pa_context_get_source_output_info_list", sourceOutputStub) ?: emptyList()
            // Name any device we have not seen yet. Priming at open catches the
            // devices that existed then, and this catches one plugged in since,
            // which is otherwise a row whose device column stays blank for the
            // life of the mixer.
            playback.asSequence().map { it.deviceIndex }.distinct()
                .filter { it != INVALID_INDEX && !sinkNames.containsKey(it) }
                .forEach { resolveDeviceName(StreamDirection.PLAYBACK, it) }
            capture.asSequence().map { it.deviceIndex }.distinct()
                .filter { it != INVALID_INDEX && !sourceNames.containsKey(it) }
                .forEach { resolveDeviceName(StreamDirection.CAPTURE, it) }
            playback + capture
        }
        collected.forEach(::noted)
        return collected
    }

    private fun noted(row: Row) {
        silence.seen(row.handle)
        if (row.deviceIndex == INVALID_INDEX) return
        lastDeviceIndexes[row.handle] = row.deviceIndex
        if (appearedAt.containsKey(row.handle)) placedAt.putIfAbsent(row.handle, System.nanoTime())
    }

    /** One introspection walk into [rows]. Caller holds [roundTrip]. */
    private fun walk(symbol: String, stub: MemorySegment): List<Row>? = collect { token ->
        lib.handle(symbol).invokeExact(pulse.context, stub, token) as MemorySegment
    }

    /**
     * One stream by its index, through the same callback the walk uses, which
     * answers with that one row or with none for a stream that has gone.
     * Caller holds [roundTrip].
     */
    private fun walkOne(handle: PulseStreamHandle): List<Row>? {
        val (symbol, stub) = when (handle.direction) {
            StreamDirection.PLAYBACK -> "pa_context_get_sink_input_info" to sinkInputStub
            StreamDirection.CAPTURE -> "pa_context_get_source_output_info" to sourceOutputStub
        }
        return collect { token ->
            lib.handle(symbol).invokeExact(pulse.context, handle.index, stub, token) as MemorySegment
        }
    }

    /** Issue one introspection into [rows] and wait for its end. Caller holds [roundTrip]. */
    private inline fun collect(issue: (MemorySegment) -> MemorySegment): List<Row>? = pulse.locked {
        rows.clear()
        rowsComplete = false
        val op = issue(beginRoundTrip())
        if (op.address() == 0L) return@locked null
        pulse.releaseOperation(op)
        if (!awaitFlag { rowsComplete }) return@locked null
        rows.toList()
    }

    /**
     * One stream as the server describes it now, read on its own, or null for
     * one that is not there.
     *
     * What an event about one stream is answered with, and what a setter reads
     * before it records the value it replaces. Both used to list every stream on
     * the machine in both directions to find the one they wanted.
     */
    private fun streamNow(handle: PulseStreamHandle): AudioStream? = rowNow(handle)?.toStream()

    private fun rowNow(handle: PulseStreamHandle): Row? = rowsNow(handle)?.firstOrNull()

    /** The same, empty for a stream that is not there and null where the server did not answer. */
    private fun rowsNow(handle: PulseStreamHandle): List<Row>? {
        val found = roundTrip.withLock {
            if (isReleased) return null
            val rows = walkOne(handle) ?: return null
            rows.filter { it.deviceIndex != INVALID_INDEX && !deviceNames(it.direction).containsKey(it.deviceIndex) }
                .forEach { resolveDeviceName(it.direction, it.deviceIndex) }
            rows
        }
        found.forEach(::noted)
        return found
    }

    /**
     * How many round trips this mixer has issued, which a test reads before and
     * after a burst of events to hold the cost of one down.
     */
    internal fun roundTripsSoFar(): Long = generation.get()

    /** How many stream events it has queued for an answer, for the same test. */
    internal fun eventsSoFar(): Long = eventsTaken.get()

    /**
     * One change on the server, or false where the mixer closed while it waited
     * its turn. After that nothing would put it back.
     */
    private inline fun change(body: () -> Boolean): Boolean = roundTrip.withLock { !closed.get() && body() }

    override fun setVolume(id: StreamId, volume: Float): Boolean =
        awaitSettled(id) && streamChanges.setVolume(id, volume)

    override fun setMuted(id: StreamId, muted: Boolean): Boolean =
        awaitSettled(id) && streamChanges.setMuted(id, muted)

    override fun hush(to: Float, fade: Fade?, which: (AudioStream) -> Boolean): Hush =
        streamChanges.hush(to, fade, which)

    /**
     * Wait until what a stream reads is its own, and answer whether it can be
     * asked for a change. Outside every lock, so nothing else is held up by it.
     */
    private fun awaitSettled(id: StreamId): Boolean {
        val handle = PulseStreamHandle.parse(id) ?: return false
        if (closed.get()) return false
        if (!streamChanges.isOwed(id)) silence.outwait(handle) { rowNow(handle)?.let { !isSettled(it) } }
        return !closed.get()
    }

    /**
     * Whether the volume and the mute of a stream are its own by now.
     *
     * PulseAudio knows them before it has the stream. pipewire-pulse lists one
     * before it has heard of either, see [PulseSilence], and then with what it
     * came up with. The session manager writes what it remembers for the
     * application over that and only then gives it a device, and the news of the
     * device can overtake the other by a moment.
     */
    private fun isSettled(row: Row): Boolean {
        val levels = row.levels
        if ((levels == null || levels.isNotEmpty() && levels.max() == 0) && silence.isInDoubt(row.handle)) return false
        val time = System.nanoTime()
        val age = time - (appearedAt[row.handle] ?: return true)
        val placed = placedAt[row.handle] ?: return age > UNPLACED_NANOS
        return time - placed > OVERTAKEN_NANOS || age > PLACED_NANOS
    }

    /**
     * One request after the other. What waits behind one that is not answered
     * would be carried out when the process goes on, long after it was meant.
     *
     * A refusal of one does not cost the other its turn. A stream whose volume
     * cannot be put back is at least to be heard again.
     */
    private fun changeStream(write: StreamWrite<List<Int>>): StreamAnswer {
        val handle = PulseStreamHandle.parse(write.id) ?: return StreamAnswer.GONE
        val requests = listOfNotNull(
            muteOf(handle, true).takeIf { write.muted == true },
            write.level?.let { volumeOf(handle, it) },
            muteOf(handle, false).takeIf { write.muted == false },
        )
        var answer = StreamAnswer.TAKEN
        requests.forEach { request ->
            when (controlStream(request)) {
                0 -> Unit
                NO_ANSWER -> return StreamAnswer.NONE
                PulseAbi.ERR_NOENTITY -> return StreamAnswer.GONE
                else -> answer = StreamAnswer.REFUSED
            }
        }
        return answer
    }

    /** One whose volume cannot be set has a volume of no channels here, and a hush can only silence it. */
    private fun readingOf(row: Row) = StreamReading(
        stream = row.toStream(),
        level = row.levels ?: emptyList(),
        muted = row.muted,
        memory = row.memory,
        own = row.ownName,
        isSettled = isSettled(row),
    )

    /** The streams of this server as [StreamChanges] sees them, with volumes on the server's own cubic scale. */
    private inner class PulseStreams : StreamServer<List<Int>> {

        override fun readAll(): List<StreamReading<List<Int>>>? = rowsNow()?.map(::readingOf)

        /**
         * One stream is looked at right before it is written to, so the
         * connection for that is made ready first. Opening it in between would
         * leave a gap in which somebody could change the stream unseen.
         */
        override fun read(ids: Set<StreamId>): List<StreamReading<List<Int>>>? {
            val only = ids.singleOrNull() ?: return readAll()?.filter { it.stream.id in ids }
            val handle = PulseStreamHandle.parse(only) ?: return emptyList()
            writerNow()
            return rowsNow(handle)?.map(::readingOf).also { looked = it?.singleOrNull() }
        }

        /** What the last look at one stream found. */
        private var looked: StreamReading<List<Int>>? = null

        /** The streams whose process did not answer. */
        private val unanswering = HashSet<StreamId>()

        override fun write(writes: List<StreamWrite<List<Int>>>): List<StreamAnswer> = writes.map { write ->
            val before = looked?.takeIf { it.stream.id == write.id } ?: read(setOf(write.id))?.singleOrNull()
            if (write.id in unanswering) lastWord(write, before) else tell(write, before)
        }

        private fun tell(write: StreamWrite<List<Int>>, before: StreamReading<List<Int>>?): StreamAnswer {
            val answer = (writerNow() ?: this@PulseMixer).changeStream(write)
            if (answer != StreamAnswer.NONE) return answer.onceHeardOf(write, before)
            log.info("the process of {} does not answer, so the others are asked over another connection", write.id)
            unanswering += write.id
            writer?.close()
            writer = null
            return answer
        }

        /** The one there is, or another where it has been lost. Null where this mixer has lost its own. */
        private fun writerNow(): PulseMixer? {
            writer?.takeIf { it.isConnected() }?.let { return it }
            writer?.close()
            writer = if (isConnected()) writerOrNull(applicationName) else null
            return writer
        }

        /**
         * Over a connection of its own, where it is the first and is handed on
         * to wait until the process answers, whether or not this one is still
         * here. A volume and a mute are two requests, and take a connection each
         * where the first is not answered.
         */
        private fun lastWord(write: StreamWrite<List<Int>>, before: StreamReading<List<Int>>?): StreamAnswer {
            val answer = alone(write)
            if (answer != StreamAnswer.NONE) {
                unanswering -= write.id
                return answer.onceHeardOf(write, before)
            }
            if (write.level == null || write.muted == null) return answer
            // In the order changeStream has them, so this is the one it did not come to.
            return alone(StreamWrite(write.id, write.level.takeIf { write.muted }, write.muted.takeIf { !write.muted }))
        }

        private fun alone(write: StreamWrite<List<Int>>): StreamAnswer =
            writerOrNull(applicationName)?.use { it.changeStream(write) } ?: StreamAnswer.NONE

        /** The answer, given once this connection knows of all that was carried out. */
        private fun StreamAnswer.onceHeardOf(write: StreamWrite<List<Int>>, before: StreamReading<List<Int>>?) = when {
            this == StreamAnswer.TAKEN -> heardOf(write, before)
            this == StreamAnswer.REFUSED && write.level != null && write.muted != null -> {
                heardOf(StreamWrite(write.id, null, write.muted), before)
                this
            }
            else -> this
        }

        override fun scaled(level: List<Int>, factor: Float): List<Int> {
            val cubic = cbrt(factor.toDouble())
            return level.map { (it * cubic).roundToInt() }
        }

        override fun flat(like: List<Int>, volume: Float): List<Int> {
            val level = lib.handle("pa_sw_volume_from_linear").invokeExact(volume.toDouble()) as Int
            return List(like.size) { level }
        }

        /** pipewire-pulse keeps a volume as a linear float and rounds it back. */
        override fun isSame(one: List<Int>, other: List<Int>): Boolean =
            one.size == other.size && one.indices.all { PulseVolumeTurns.isSame(one[it], other[it]) || isSameLinear(one[it], other[it]) }

        private fun isSameLinear(one: Int, other: Int): Boolean = isSameVolume(linear(one), linear(other))

        private fun linear(level: Int): Float = (level.toDouble() / PulseAbi.VOLUME_NORM).pow(3).toFloat()
    }

    /** A capture stream moves to another input. The call differs, the shape does not. */
    override fun moveTo(id: StreamId, device: DeviceId): Boolean {
        val handle = PulseStreamHandle.parse(id) ?: return false
        if (closed.get()) return false
        val symbol = when (handle.direction) {
            StreamDirection.PLAYBACK -> "pa_context_move_sink_input_by_name"
            StreamDirection.CAPTURE -> "pa_context_move_source_output_by_name"
        }
        return change {
            awaitControl { call, token ->
                lib.handle(symbol).invokeExact(
                    pulse.context, handle.index, call.allocateUtf8(device.value),
                    successStub, token,
                ) as MemorySegment
            }
        }
    }

    override fun setDeviceVolume(device: DeviceId, volume: Float): Boolean {
        if (closed.get()) return false
        return change {
            if (deviceRow(device) == null) return@change false
            if (!isOwned(device)) devices.beforeVolume(device.value)
            // Read since, so it carries the channel count the device has now.
            val row = deviceRow(device) ?: return@change false
            applyDeviceVolume(device, row, volume)
        }
    }

    override fun setDeviceMuted(device: DeviceId, muted: Boolean): Boolean {
        if (closed.get()) return false
        return change {
            val row = deviceRow(device) ?: return@change false
            if (!isOwned(device)) devices.beforeMute(device.value)
            applyDeviceMute(device, row, muted)
        }
    }

    /**
     * Not undone by [restoreAll], unlike everything else here.
     *
     * A default a user picked in a settings screen is a decision rather than a
     * change made on their behalf, and putting it back at the end of the
     * process would undo the thing they asked for.
     */
    override fun setDefaultDevice(device: DeviceId): Boolean {
        if (closed.get()) return false
        return change {
            val row = deviceRow(device) ?: return@change false
            val symbol = when (row.device.direction) {
                StreamDirection.PLAYBACK -> "pa_context_set_default_sink"
                StreamDirection.CAPTURE -> "pa_context_set_default_source"
            }
            awaitControl { call, token ->
                lib.handle(symbol).invokeExact(
                    pulse.context, call.allocateUtf8(device.value), successStub, token,
                ) as MemorySegment
            }
        }
    }

    override fun cards(): List<AudioCard> = roundTrip.withLock {
        if (closed.get()) emptyList() else cardsNow().values.toList()
    }

    /** Every card by the server's number for it, also while closing. Caller holds [roundTrip]. */
    private fun cardsNow(): Map<Int, AudioCard> = pulse.locked {
        collectedCards.clear()
        cardsComplete = false
        val op = lib.handle("pa_context_get_card_info_list")
            .invokeExact(pulse.context, cardStub, beginRoundTrip()) as MemorySegment
        if (op.address() == 0L) return@locked emptyMap()
        pulse.releaseOperation(op)
        if (!awaitFlag { cardsComplete }) return@locked emptyMap()
        collectedCards.toMap()
    }

    override fun setCardProfile(card: CardId, profile: String): Boolean {
        if (closed.get()) return false
        return change { devices.changeProfile(card.value, profile) }
    }

    override fun setDevicePort(device: DeviceId, port: String): Boolean {
        if (closed.get()) return false
        return change { deviceRow(device) != null && !isOwned(device) && devices.changePort(device.value, port) }
    }

    override fun createVirtualSink(name: String, channels: Int): DeviceId? {
        if (closed.get()) return null
        val safe = sanitise(name) ?: return null
        // The map is built from what the count means rather than looked up in a
        // table of two. The table clamped: a caller asking for a six-channel bus
        // was handed a stereo one, with a true return and a device id, and found
        // out by hearing four of its channels vanish. Null is the answer for a
        // count this server cannot lay out, which is the same answer every other
        // refusal here gives.
        val map = PulseAbi.channelMapTextOf(ChannelLayout.defaultFor(channels)) ?: run {
            log.info("no channel map for a {}-channel device; refusing rather than making a narrower one", channels)
            return null
        }
        return loadModule(
            safe,
            "module-null-sink",
            "sink_name=$safe channel_map=$map sink_properties=device.description=$safe",
        )
    }

    override fun removeVirtualSink(id: DeviceId): Boolean {
        // Only what this process created. Unloading a module somebody else
        // loaded is exactly the kind of reach this library does not take, and a
        // caller that could ask for it by name would be one call away from
        // removing a user's own configuration.
        return change { removeOwned(id.value) }
    }

    /**
     * One device playing what several play, as a server module.
     *
     * Both the name and the targets travel unescaped inside a flat argument
     * string, so anything carrying a space or a quote is refused rather than
     * escaped. The length ceiling applies to the name this makes and not to the
     * devices it names, which the server named already: see [safeInArgument].
     */
    override fun combineSinks(name: String, devices: List<DeviceId>): DeviceId? {
        if (closed.get()) return null
        val safe = sanitise(name) ?: return null
        if (devices.isEmpty()) return null
        if (devices.any { !safeInArgument(it.value) }) return null
        val slaves = devices.map { it.value }
        return loadModule(
            safe,
            "module-combine-sink",
            "sink_name=$safe slaves=${slaves.joinToString(",")}",
        )
    }

    override fun restoreAll() {
        // A close puts everything back itself, and after it there is no server
        // to ask.
        if (closed.get()) return
        undoEverything()
    }

    private fun undoEverything() {
        // The order is load-bearing throughout, and it goes from what makes
        // devices exist to what is set on them.
        //
        // Modules first: a stream restored onto a device that is about to
        // vanish ends up somewhere nobody chose. Then profiles, ports and what
        // is set on them, in the order [PulseDeviceUndo] gives. The streams
        // last, on the devices that are left standing.
        ownedModules.keys.toList().forEach { name -> attempt { roundTrip.withLock { removeOwned(name) } } }
        attempt { devices.putBack() }
        attempt { streamChanges.restoreAll() }
    }

    /** One part of a restore, whose failure must not cost the parts after it. */
    private inline fun attempt(part: () -> Unit) {
        runCatching(part).onFailure { log.warn("a part of the restore failed: {}", it.message) }
    }

    private fun isConnected(): Boolean = roundTrip.withLock {
        !isReleased && pulse.locked { lib.handle("pa_context_get_state").invokeExact(pulse.context) as Int == PulseAbi.CONTEXT_READY }
    }

    private fun refusal(): String = if (controlError == 0) "no answer" else lib.strerror(controlError)

    override fun onStreamsChanged(handler: (StreamEvent) -> Unit): () -> Unit {
        listeners.add(handler)
        return { listeners.remove(handler) }
    }

    /**
     * A monitor stream per watch, torn down by the cancel this returns.
     *
     * The peak arrives on the mainloop thread, so it is handed to the dispatcher
     * before the consumer sees it -- the same rule as every other callback here,
     * and the more important for running at [PulseAbi.METER_RATE] a second.
     */
    override fun meter(id: StreamId, handler: (Float) -> Unit): () -> Unit {
        val handle = PulseStreamHandle.parse(id) ?: return {}
        if (closed.get()) return {}
        // Playback only, and Capability.CAPTURE_METERING is absent to say so.
        // The narrowing this is built on, pa_stream_set_monitor_stream, takes a
        // sink input index and exists because a sink's monitor carries
        // everything the sink plays. A real source has no such call: the only
        // level available for a capture row is the device's own, shared by
        // every application reading it, and showing one application's row
        // moving because another is talking would be worse than showing no
        // meter at all.
        if (handle.direction != StreamDirection.PLAYBACK) return {}
        val index = handle.index
        val monitor = monitorSourceFor(handle) ?: run {
            log.debug("no monitor source for stream {}; nothing to meter", index)
            return {}
        }
        val meter = PulseMeter.openOrNull(
            pulse, monitor, index,
            onPeak = { peak ->
                ignoringFailure { dispatch.execute { ignoringFailure { handler(peak) } } }
            },
            onFailure = { log.debug("meter for {} failed: {}", index, it) },
        ) ?: return {}
        meters.add(meter)
        return {
            if (meters.remove(meter)) meter.close()
        }
    }

    /**
     * The monitor source of the sink the stream is playing to.
     *
     * A monitor belongs to a sink rather than to a stream, so this is two
     * questions: which sink, then that sink's monitor. A stream that is not
     * routed anywhere has neither.
     */
    private fun monitorSourceFor(handle: PulseStreamHandle): String? {
        val sinkIndex = rowSinkIndex(handle) ?: return null
        return roundTrip.withLock {
            monitorName = null
            pulse.locked {
                deviceLookupComplete = false
                val op = lib.handle("pa_context_get_sink_info_by_index")
                    .invokeExact(pulse.context, sinkIndex, monitorStub, beginRoundTrip()) as MemorySegment
                if (op.address() == 0L) return@locked
                pulse.releaseOperation(op)
                awaitFlag { deviceLookupComplete }
            }
            monitorName
        }
    }

    /** Which device a stream is on now, read for that stream alone. */
    private fun rowSinkIndex(handle: PulseStreamHandle): Int? {
        streamNow(handle)
        return lastDeviceIndexes[handle]
    }

    /** Reads only the monitor source name. The device list has its own callback. */
    fun onMonitorSink(unusedContext: MemorySegment, info: MemorySegment, eol: Int, userData: MemorySegment) {
        runCatching {
            if (!ours(userData)) return@runCatching
            if (eol != 0) {
                deviceLookupComplete = true
                pulse.signal()
                return@runCatching
            }
            if (info.address() == 0L) return@runCatching
            monitorName = info.reinterpret(PulseAbi.SINK_INFO_MONITOR_HEAD)
                .get(ValueLayout.ADDRESS, PulseAbi.SINK_INFO_MONITOR_SOURCE_NAME).readCString()
        }.onFailure { log.warn("monitor sink callback threw: {}", it.message) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        listeners.clear()
        // Drain the event thread before restoring: it enumerates, and an
        // enumeration in flight holds the round-trip lock the restore needs.
        // Its work stops quickly because streams() answers empty once closed.
        dispatch.shutdown()
        ignoringFailure { dispatch.awaitTermination(2, TimeUnit.SECONDS) }
        meters.forEach { ignoringFailure { it.close() } }
        meters.clear()
        ignoringFailure { restoreOnClose() }
        // What was asked for between that restore and this goes back too.
        ignoringFailure { streamChanges.close() }
        writer?.close()
        // Under the round-trip lock, because closing frees the mainloop and the
        // arena holding every upcall stub. A caller that passed the closed check
        // a moment earlier is inside a round trip right now, and the flag alone
        // does not wait for it.
        roundTrip.withLock {
            isReleased = true
            pulse.close()
        }
    }

    /** The server as [PulseDeviceUndo] sees it. */
    private inner class DeviceServer : PulseDeviceServer {
        override fun read(device: String): PulseDeviceReading? =
            deviceRows[device]?.let { deviceNow(it) }?.reading()

        override fun activeProfiles(): Map<Int, PulseCardProfile> = buildMap {
            cardsNow().forEach { (index, card) ->
                card.activeProfile?.let { put(index, PulseCardProfile(card.id.value, it)) }
            }
        }

        override fun setVolume(device: String, volume: ByteArray): Boolean {
            val row = deviceRows[device] ?: return false
            return putBackDeviceVolume(DeviceId(device), row, volume)
        }

        override fun setMuted(device: String, muted: Boolean): Boolean {
            val row = deviceRows[device] ?: return false
            return applyDeviceMute(DeviceId(device), row, muted)
        }

        override fun setPort(device: String, port: String): Boolean {
            val row = deviceRows[device] ?: return false
            val symbol = when (row.device.direction) {
                StreamDirection.PLAYBACK -> "pa_context_set_sink_port_by_name"
                StreamDirection.CAPTURE -> "pa_context_set_source_port_by_name"
            }
            return awaitControl { call, token ->
                lib.handle(symbol).invokeExact(
                    pulse.context, call.allocateUtf8(device), call.allocateUtf8(port),
                    successStub, token,
                ) as MemorySegment
            }
        }

        override fun setProfile(card: String, profile: String): Boolean = awaitControl { call, token ->
            lib.handle("pa_context_set_card_profile_by_name").invokeExact(
                pulse.context, call.allocateUtf8(card), call.allocateUtf8(profile),
                successStub, token,
            ) as MemorySegment
        }

        override fun refusal(): String = this@PulseMixer.refusal()

        override fun <T> exclusively(body: () -> T): T = roundTrip.withLock { body() }

        override fun nanoTime(): Long = System.nanoTime()

        override fun pause(nanos: Long) = pauseFor(nanos)
    }

    /**
     * Load a module and remember what it made, or null when the server refused
     * or would call the device something else.
     *
     * The index comes back through a callback rather than a return value, which
     * is why this waits: a caller that got a device id without knowing the load
     * succeeded would have a name for something that does not exist.
     */
    private fun loadModule(name: String, module: String, argument: String): DeviceId? = roundTrip.withLock {
        // Asked again, because after a close nothing would take the device away.
        if (closed.get()) return@withLock null
        if (!isFree(name)) {
            log.info("no device called {}: the name is taken, or not one this server gives", name)
            return@withLock null
        }
        val index = pulse.locked {
            Arena.ofConfined().use { call ->
                loadedModuleIndex = PulseAbi.INVALID_INDEX
                loadPending = true
                val op = lib.handle("pa_context_load_module").invokeExact(
                    pulse.context, call.allocateUtf8(module), call.allocateUtf8(argument),
                    moduleIndexStub, beginRoundTrip(),
                ) as MemorySegment
                if (op.address() == 0L) {
                    loadPending = false
                    return@locked PulseAbi.INVALID_INDEX
                }
                pulse.releaseOperation(op)
                if (!awaitFlag { !loadPending }) return@locked PulseAbi.INVALID_INDEX
                loadedModuleIndex
            }
        }
        if (index == PulseAbi.INVALID_INDEX) {
            log.info("the server refused {} ({})", module, pulse.lastError())
            return@withLock null
        }
        if (!awaitSink(name) { it?.owner == index }) {
            // A name can belong to a card or a cached sample too, which nothing
            // above asked about, and the device has another one then.
            log.info("the server did not call its device {}; taking it away again", name)
            if (!unloadModule(index)) {
                primeDeviceNames()
                deviceRows.values.firstOrNull { it.owner == index }
                    ?.let { ownedModules[it.device.id.value] = Made(index, it.index) }
            }
            return@withLock null
        }
        ownedModules[name] = Made(index, checkNotNull(deviceRows[name]).index)
        // The device list changed, so the cached rows are one device short
        // until somebody walks it again.
        primeDeviceNames()
        DeviceId(name)
    }

    /**
     * Whether a device made as [name] would have that name to itself. Caller
     * holds [roundTrip].
     *
     * The id handed back is the name, so it has to mean the new device and
     * nothing else. pipewire-pulse makes a second device of a name it already
     * has, and an id would then reach either one. PulseAudio gives the second
     * another name, and does the same to a name with characters it does not
     * take, which it also refuses to look up.
     */
    private fun isFree(name: String): Boolean {
        confirmMade(name)
        if (ownedModules.containsKey(name)) return false
        return StreamDirection.entries.none { direction ->
            deviceNow(name, direction)?.device?.id?.value == name || deviceLookupError == PulseAbi.ERR_INVALID
        }
    }

    /**
     * What made the device called [name], once the server has said that the
     * device is still there. Caller holds [roundTrip].
     *
     * A device can be taken away from outside, and its module goes with it.
     * pipewire-pulse gives the number of that module to the next one anybody
     * loads, so an unload by the number alone could take away somebody else's.
     * The record of a device that is gone is dropped here, and the name is free
     * again. A server that does not answer has said nothing, and the record
     * stays.
     */
    private fun confirmMade(name: String): Made? {
        val made = ownedModules[name] ?: return null
        val now = sinkNow(name)
        if (now != null && now.index == made.sink && now.owner == made.module) return made
        if (now != null || deviceLookupError != 0) ownedModules.remove(name)
        return null
    }

    /**
     * Take away a device made here, and see its name free again. A device the
     * server would not take away keeps its record. Caller holds [roundTrip].
     */
    private fun removeOwned(name: String): Boolean {
        val made = confirmMade(name) ?: return false
        if (!unloadModule(made.module)) {
            log.info("the server did not take away the device {}: {}", name, refusal())
            return false
        }
        ownedModules.remove(name)
        if (!awaitSink(name) { it?.index != made.sink }) log.debug("{} is still listed after its removal", name)
        return true
    }

    private fun sinkNow(name: String): DeviceRow? =
        deviceNow(name, StreamDirection.PLAYBACK)?.takeIf { it.device.id.value == name }

    /**
     * Whether [expected] came to hold for the sink called [name], which is null
     * where there is none. Caller holds [roundTrip].
     *
     * Waited for because pipewire-pulse can answer a load and an unload a moment
     * before its list has followed.
     */
    private fun awaitSink(name: String, expected: (DeviceRow?) -> Boolean): Boolean {
        val deadline = System.nanoTime() + INTROSPECT_TIMEOUT_NANOS
        while (!expected(sinkNow(name))) {
            if (System.nanoTime() > deadline) return false
            pauseFor(DEVICE_POLL_NANOS)
        }
        return true
    }

    private fun unloadModule(index: Int): Boolean = awaitControl { _, token ->
        lib.handle("pa_context_unload_module").invokeExact(
            pulse.context, index, successStub, token,
        ) as MemorySegment
    }

    /**
     * A module argument is a flat string of `key=value` pairs, so a name with a
     * space or a quote in it would be read as more arguments than were meant.
     * Refused rather than escaped: the set of names a device may have is not
     * this library's to widen, and a caller that gets null has been told
     * exactly what happened.
     */
    private fun sanitise(name: String): String? =
        name.takeIf { it.length <= MAX_DEVICE_NAME && safeInArgument(it) }

    /**
     * The same question for a device the server named rather than one this
     * library minted.
     *
     * Characters only, and no length, which is the whole difference from
     * [sanitise]. A sink is routinely called something like
     * `alsa_output.usb-Focusrite_Scarlett_2i2_USB_Y7CW0123456-00.analog-stereo`,
     * which is past any ceiling worth setting, so holding a combined sink's
     * targets to the one above refused the call on most real hardware. The
     * ceiling belongs to the name this library chooses, which is also the
     * description a person reads.
     */
    private fun safeInArgument(name: String): Boolean =
        name.isNotBlank() && name.all(::isNameCharacter)

    private fun isNameCharacter(character: Char): Boolean =
        character.isLetterOrDigit() || character == '_' || character == '.' || character == '-'

    private fun restoreOnClose() {
        val outstanding = streamChanges.outstanding + devices.outstanding + ownedModules.size
        if (outstanding == 0) return
        log.info("restoring {} setting(s) this process changed", outstanding)
        undoEverything()
    }

    // -- devices ----------------------------------------------------------------

    /** One device as the last walk saw it, with the channel count a cvolume needs. */
    private class DeviceRow(
        val device: AudioDevice,
        val channels: Int,
        val cvolume: ByteArray?,
        val index: Int,
        val card: Int,
        /** The module that made it, read for sinks alone, which are all that is made here. */
        val owner: Int = INVALID_INDEX,
    ) {
        fun reading() = PulseDeviceReading(
            device.id.value, index, device.activePort, card.takeIf { it != INVALID_INDEX }, cvolume, device.muted,
        )
    }

    /**
     * The row for a device, refreshing the cache once if the name is new or
     * what was cached is not usable.
     *
     * A name that is in neither facility after a refresh is a device that is
     * gone, and every control on it answers false rather than guessing which
     * call to make.
     *
     * A channel count of zero is the case worth refreshing for. A device that
     * has just been created is registered before its volume is, so a walk that
     * catches it in between caches a row whose cvolume carries no channels at
     * all, and a control built on that count is one the server accepts and
     * applies to nothing.
     */
    private fun deviceRow(device: DeviceId): DeviceRow? {
        deviceRows[device.value]?.takeIf { it.channels > 0 }?.let { return it }
        primeDeviceNames()
        return deviceRows[device.value]
    }

    /**
     * One device as the server describes it now, or null for one that is gone.
     * Caller holds [roundTrip].
     *
     * What a setter reads before it records the value it replaces. The mixer
     * hears about streams and not about devices, so [deviceRows] can be as old
     * as the mixer is, and a value recorded from there puts back something a
     * person has changed since.
     */
    private fun deviceNow(row: DeviceRow): DeviceRow? = deviceNow(row.device.id.value, row.device.direction)

    private fun deviceNow(name: String, direction: StreamDirection): DeviceRow? {
        val (symbol, stub) = when (direction) {
            StreamDirection.PLAYBACK -> "pa_context_get_sink_info_by_name" to sinkStub
            StreamDirection.CAPTURE -> "pa_context_get_source_info_by_name" to sourceStub
        }
        return pulse.locked {
            Arena.ofConfined().use { call ->
                lastDeviceRow = null
                deviceLookupError = 0
                deviceLookupComplete = false
                val op = lib.handle(symbol).invokeExact(
                    pulse.context, call.allocateUtf8(name), stub, beginRoundTrip(),
                ) as MemorySegment
                if (op.address() == 0L) return@locked null
                pulse.releaseOperation(op)
                if (!awaitFlag { deviceLookupComplete }) null else lastDeviceRow
            }
        }
    }

    private fun applyDeviceVolume(device: DeviceId, row: DeviceRow, volume: Float): Boolean {
        // Stereo where the count is not usable, which is the same fallback the
        // stream side takes and for the same reason: one channel of two is a
        // request the server accepts and a user hears half of.
        val channels = row.channels.takeIf { it in 1..PulseAbi.CHANNELS_MAX } ?: FALLBACK_CHANNELS
        return sendDeviceVolume(device, row) { call -> flatVolume(call, channels, volume) }
    }

    /**
     * The volume [found] on a device, every channel as it was.
     *
     * A device can come back with another channel count, after a change of
     * profile for one, and a server refuses a volume that does not match it.
     * The loudest channel goes on all of them then.
     */
    private fun putBackDeviceVolume(device: DeviceId, row: DeviceRow, found: ByteArray): Boolean =
        sendDeviceVolume(device, row) { call ->
            val cvolume = foundVolume(call, found)
            if (row.channels in 1..PulseAbi.CHANNELS_MAX && row.channels != channelsOf(cvolume)) {
                val loudest = lib.handle("pa_cvolume_max").invokeExact(cvolume) as Int
                lib.handle("pa_cvolume_set").invokeExact(cvolume, row.channels, loudest) as MemorySegment
            }
            cvolume
        }

    private fun sendDeviceVolume(device: DeviceId, row: DeviceRow, volume: (Arena) -> MemorySegment): Boolean {
        val symbol = when (row.device.direction) {
            StreamDirection.PLAYBACK -> "pa_context_set_sink_volume_by_name"
            StreamDirection.CAPTURE -> "pa_context_set_source_volume_by_name"
        }
        return awaitControl { call, token ->
            val cvolume = volume(call)
            lib.handle(symbol).invokeExact(
                pulse.context, call.allocateUtf8(device.value), cvolume, successStub, token,
            ) as MemorySegment
        }
    }

    private fun applyDeviceMute(device: DeviceId, row: DeviceRow, muted: Boolean): Boolean {
        val symbol = when (row.device.direction) {
            StreamDirection.PLAYBACK -> "pa_context_set_sink_mute_by_name"
            StreamDirection.CAPTURE -> "pa_context_set_source_mute_by_name"
        }
        return awaitControl { call, token ->
            lib.handle(symbol).invokeExact(
                pulse.context, call.allocateUtf8(device.value), if (muted) 1 else 0,
                successStub, token,
            ) as MemorySegment
        }
    }

    /**
     * Whether a device is one of our own, or the monitor of one. What is set on
     * those is not recorded: a restore takes them away.
     */
    private fun isOwned(device: DeviceId): Boolean = ownedModules.containsKey(device.value.removeSuffix(MONITOR_SUFFIX))

    // -- control, each waiting for the server's own answer ----------------------

    /** The request for a volume of every channel of one stream. */
    private fun volumeOf(handle: PulseStreamHandle, levels: List<Int>): (Arena, MemorySegment) -> MemorySegment {
        val symbol = when (handle.direction) {
            StreamDirection.PLAYBACK -> "pa_context_set_sink_input_volume"
            StreamDirection.CAPTURE -> "pa_context_set_source_output_volume"
        }
        return { call, token ->
            val cvolume = call.allocate(PulseAbi.CVOLUME_SIZE, 4)
            cvolume.set(ValueLayout.JAVA_BYTE, PulseAbi.CVOLUME_CHANNELS, levels.size.toByte())
            MemorySegment.copy(levels.toIntArray(), 0, cvolume, ValueLayout.JAVA_INT, PulseAbi.CVOLUME_VALUES, levels.size)
            lib.handle(symbol).invokeExact(
                pulse.context, handle.index, cvolume, successStub, token,
            ) as MemorySegment
        }
    }

    private fun muteOf(handle: PulseStreamHandle, muted: Boolean): (Arena, MemorySegment) -> MemorySegment {
        val symbol = when (handle.direction) {
            StreamDirection.PLAYBACK -> "pa_context_set_sink_input_mute"
            StreamDirection.CAPTURE -> "pa_context_set_source_output_mute"
        }
        return { _, token ->
            lib.handle(symbol).invokeExact(
                pulse.context, handle.index, if (muted) 1 else 0, successStub, token,
            ) as MemorySegment
        }
    }

    /**
     * Issue one request about a stream and return its error code, which is zero
     * where it was carried out and [NO_ANSWER] where nobody said.
     */
    private fun controlStream(issue: (Arena, MemorySegment) -> MemorySegment): Int = roundTrip.withLock {
        if (isReleased) return PulseAbi.ERR_NOENTITY
        val asked = pulse.locked {
            val token = beginRoundTrip()
            val control = StreamControl(token.address()).also { streamControl = it }
            Arena.ofConfined().use { call ->
                val op = issue(call, token)
                if (op.address() == 0L) control.answer(pulse.errno()) else pulse.releaseOperation(op)
            }
            control
        }
        asked.await().also { pulse.locked { streamControl = null } }
    }

    /**
     * Issue an operation and return what the server said about it.
     *
     * Not whether the request was accepted: `pa_context_*` hands back a live
     * operation for a stream that has already gone, and reports the failure
     * through the callback a moment later. A mixer slider that springs back when
     * the application closes mid-drag can only be drawn on top of the real
     * answer.
     */
    private fun awaitControl(issue: (Arena, MemorySegment) -> MemorySegment): Boolean = roundTrip.withLock {
        pulse.locked {
            Arena.ofConfined().use { call ->
                controlSuccess = false
                controlError = 0
                controlPending = true
                val op = runCatching { issue(call, beginRoundTrip()) }.getOrElse {
                    controlPending = false
                    throw it
                }
                if (op.address() == 0L) {
                    controlError = pulse.errno()
                    controlPending = false
                    return@locked false
                }
                pulse.releaseOperation(op)
                if (!awaitFlag { !controlPending }) return@locked false
                controlSuccess
            }
        }
    }

    // -- upcalls, on the mainloop thread with its lock held ---------------------

    // Public rather than internal: Kotlin mangles an internal name and
    // findVirtual looks up what is written.

    fun onSinkInput(unusedContext: MemorySegment, info: MemorySegment, eol: Int, userData: MemorySegment) {
        runCatching {
            // A reply to a request nobody is waiting for any more. Answering it
            // would end the round trip that is waiting now.
            if (!ours(userData)) return@runCatching
            if (eol != 0) {
                rowsComplete = true
                pulse.signal()
                return@runCatching
            }
            if (info.address() == 0L) return@runCatching
            val head = info.reinterpret(PulseAbi.SINK_INPUT_HEAD)
            val proplist = head.get(ValueLayout.ADDRESS, PulseAbi.SINK_INPUT_PROPLIST)
            val cvolume = head.asSlice(PulseAbi.SINK_INPUT_VOLUME, PulseAbi.CVOLUME_SIZE)
            val hasVolume = head.get(ValueLayout.JAVA_INT, PulseAbi.SINK_INPUT_HAS_VOLUME) != 0
            val isWritable = head.get(ValueLayout.JAVA_INT, PulseAbi.SINK_INPUT_VOLUME_WRITABLE) != 0
            val handle =
                PulseStreamHandle(StreamDirection.PLAYBACK, head.get(ValueLayout.JAVA_INT, PulseAbi.SINK_INPUT_INDEX))
            rows.add(
                Row(
                    handle = handle,
                    deviceIndex = head.get(ValueLayout.JAVA_INT, PulseAbi.SINK_INPUT_SINK),
                    applicationName = prop(proplist, PulseAbi.PROP_APPLICATION_NAME)
                        ?: prop(proplist, PulseAbi.PROP_APPLICATION_PROCESS_BINARY),
                    applicationId = prop(proplist, PulseAbi.PROP_APPLICATION_ID),
                    iconName = prop(proplist, PulseAbi.PROP_APPLICATION_ICON_NAME),
                    mediaName = prop(proplist, PulseAbi.PROP_MEDIA_NAME),
                    role = roleOf(proplist),
                    volume = if (hasVolume) readVolume(cvolume) else 1f,
                    levels = if (hasVolume && isWritable) levelsOf(cvolume) else emptyList(),
                    muted = head.get(ValueLayout.JAVA_INT, PulseAbi.SINK_INPUT_MUTE) != 0,
                    active = head.get(ValueLayout.JAVA_INT, PulseAbi.SINK_INPUT_CORKED) == 0,
                    ours = prop(proplist, PulseAbi.PROP_APPLICATION_PROCESS_ID)?.toLongOrNull() == OUR_PID,
                    ownName = prop(proplist, OwnProperties.STREAM_NAME)?.takeIf(OwnStreams::isOurs),
                    memory = memoryOf(handle, proplist),
                ),
            )
        }.onFailure { log.warn("sink input callback threw: {}", it.message) }
    }

    /**
     * The capture half, and deliberately the same shape as [onSinkInput]: one
     * facility along, one struct along, the same generation guard.
     */
    fun onSourceOutput(unusedContext: MemorySegment, info: MemorySegment, eol: Int, userData: MemorySegment) {
        runCatching {
            if (!ours(userData)) return@runCatching
            if (eol != 0) {
                rowsComplete = true
                pulse.signal()
                return@runCatching
            }
            if (info.address() == 0L) return@runCatching
            val head = info.reinterpret(PulseAbi.SOURCE_OUTPUT_HEAD)
            val proplist = head.get(ValueLayout.ADDRESS, PulseAbi.SOURCE_OUTPUT_PROPLIST)
            val cvolume = head.asSlice(PulseAbi.SOURCE_OUTPUT_VOLUME, PulseAbi.CVOLUME_SIZE)
            // A source output need not have a volume of its own, and where it
            // has none the field above holds nothing the server chose.
            val hasVolume = head.get(ValueLayout.JAVA_INT, PulseAbi.SOURCE_OUTPUT_HAS_VOLUME) != 0
            val handle =
                PulseStreamHandle(StreamDirection.CAPTURE, head.get(ValueLayout.JAVA_INT, PulseAbi.SOURCE_OUTPUT_INDEX))
            rows.add(
                Row(
                    handle = handle,
                    deviceIndex = head.get(ValueLayout.JAVA_INT, PulseAbi.SOURCE_OUTPUT_SOURCE),
                    applicationName = prop(proplist, PulseAbi.PROP_APPLICATION_NAME)
                        ?: prop(proplist, PulseAbi.PROP_APPLICATION_PROCESS_BINARY),
                    applicationId = prop(proplist, PulseAbi.PROP_APPLICATION_ID),
                    iconName = prop(proplist, PulseAbi.PROP_APPLICATION_ICON_NAME),
                    mediaName = prop(proplist, PulseAbi.PROP_MEDIA_NAME),
                    role = roleOf(proplist),
                    volume = if (hasVolume) readVolume(cvolume) else 1f,
                    levels = if (hasVolume) levelsOf(cvolume) else emptyList(),
                    muted = head.get(ValueLayout.JAVA_INT, PulseAbi.SOURCE_OUTPUT_MUTE) != 0,
                    active = head.get(ValueLayout.JAVA_INT, PulseAbi.SOURCE_OUTPUT_CORKED) == 0,
                    ours = prop(proplist, PulseAbi.PROP_APPLICATION_PROCESS_ID)?.toLongOrNull() == OUR_PID,
                    ownName = null,
                    memory = memoryOf(handle, proplist),
                ),
            )
        }.onFailure { log.warn("source output callback threw: {}", it.message) }
    }

    fun onSink(unusedContext: MemorySegment, info: MemorySegment, eol: Int, userData: MemorySegment) {
        runCatching {
            if (!ours(userData)) return@runCatching
            if (eol != 0) {
                deviceLookupError = if (eol < 0) pulse.errno() else 0
                deviceLookupComplete = true
                pulse.signal()
                return@runCatching
            }
            val device = reader.sink(info) ?: return@runCatching
            val index = info.reinterpret(PulseAbi.SINK_INFO_HEAD)
                .get(ValueLayout.JAVA_INT, PulseAbi.SINK_INFO_INDEX)
            sinkNames[index] = device.id.value
            // The whole row, not only the name: a control needs the facility to
            // call into and the channel count to send, and a restore needs the
            // value that was there first.
            val head = info.reinterpret(PulseAbi.SINK_INFO_HEAD)
            val row = DeviceRow(
                device,
                reader.channels(head, PulseAbi.SINK_INFO_VOLUME),
                copyOf(head.asSlice(PulseAbi.SINK_INFO_VOLUME, PulseAbi.CVOLUME_SIZE)),
                index,
                card = head.get(ValueLayout.JAVA_INT, PulseAbi.SINK_INFO_CARD),
                owner = head.get(ValueLayout.JAVA_INT, PulseAbi.SINK_INFO_OWNER_MODULE),
            )
            deviceRows[device.id.value] = row
            lastDeviceRow = row
        }.onFailure { log.warn("sink callback threw: {}", it.message) }
    }

    /** The capture device list, read only for the names a row shows. */
    fun onSource(unusedContext: MemorySegment, info: MemorySegment, eol: Int, userData: MemorySegment) {
        runCatching {
            if (!ours(userData)) return@runCatching
            if (eol != 0) {
                deviceLookupError = if (eol < 0) pulse.errno() else 0
                deviceLookupComplete = true
                pulse.signal()
                return@runCatching
            }
            val device = reader.source(info) ?: return@runCatching
            val index = info.reinterpret(PulseAbi.SOURCE_INFO_HEAD)
                .get(ValueLayout.JAVA_INT, PulseAbi.SOURCE_INFO_INDEX)
            sourceNames[index] = device.id.value
            val head = info.reinterpret(PulseAbi.SOURCE_INFO_HEAD)
            val row = DeviceRow(
                device,
                reader.channels(head, PulseAbi.SOURCE_INFO_VOLUME),
                copyOf(head.asSlice(PulseAbi.SOURCE_INFO_VOLUME, PulseAbi.CVOLUME_SIZE)),
                index,
                card = head.get(ValueLayout.JAVA_INT, PulseAbi.SOURCE_INFO_CARD),
            )
            deviceRows[device.id.value] = row
            lastDeviceRow = row
        }.onFailure { log.warn("source callback threw: {}", it.message) }
    }

    fun onCard(unusedContext: MemorySegment, info: MemorySegment, eol: Int, userData: MemorySegment) {
        runCatching {
            if (!ours(userData)) return@runCatching
            if (eol != 0) {
                cardsComplete = true
                pulse.signal()
                return@runCatching
            }
            val card = reader.card(info) ?: return@runCatching
            val index = info.reinterpret(PulseAbi.CARD_INFO_HEAD).get(ValueLayout.JAVA_INT, PulseAbi.CARD_INFO_INDEX)
            collectedCards[index] = card
        }.onFailure { log.warn("card callback threw: {}", it.message) }
    }

    /** The module index a load produced, or PA_INVALID_INDEX when it failed. */
    fun onModuleIndex(unusedContext: MemorySegment, index: Int, userData: MemorySegment) {
        ignoringFailure {
            if (!ours(userData)) return@ignoringFailure
            loadedModuleIndex = index
            loadPending = false
            pulse.signal()
        }
    }

    fun onControlSuccess(unusedContext: MemorySegment, success: Int, userData: MemorySegment) {
        ignoringFailure {
            val isTaken = streamControl?.take(userData.address(), if (success != 0) 0 else pulse.errno())
            if (isTaken == true) return@ignoringFailure
            if (!ours(userData)) return@ignoringFailure
            controlSuccess = success != 0
            // Read here, where the reply that set it is the one being told.
            controlError = if (controlSuccess) 0 else pulse.errno()
            controlPending = false
            pulse.signal()
        }
    }

    fun onSubscribe(unusedContext: MemorySegment, event: Int, index: Int, unusedUserData: MemorySegment) {
        // The event packs facility and kind into one int, and reading either without
        // masking gives a number matching nothing.
        val direction = when (event and PulseAbi.SUBSCRIPTION_EVENT_FACILITY_MASK) {
            PulseAbi.SUBSCRIPTION_EVENT_SINK_INPUT -> StreamDirection.PLAYBACK
            PulseAbi.SUBSCRIPTION_EVENT_SOURCE_OUTPUT -> StreamDirection.CAPTURE
            else -> return
        }
        val handle = PulseStreamHandle(direction, index)
        val kind = event and PulseAbi.SUBSCRIPTION_EVENT_TYPE_MASK
        // Forgotten whether or not anybody is listening. All of it is this
        // mixer's own bookkeeping rather than anything a subscriber asked for,
        // and doing it inside the dispatch below meant a mixer with no
        // subscriber kept a row for every stream the machine had ever played,
        // for the life of the process.
        if (kind == PulseAbi.SUBSCRIPTION_EVENT_REMOVE) {
            lastDeviceIndexes.remove(handle)
            silence.forget(handle)
            appearedAt.remove(handle)
            placedAt.remove(handle)
        }
        if (kind == PulseAbi.SUBSCRIPTION_EVENT_NEW) appearedAt[handle] = System.nanoTime()
        streamChanges.stir()
        if (listeners.isEmpty()) return
        val reported = when (kind) {
            PulseAbi.SUBSCRIPTION_EVENT_NEW -> PulseEventBatch.Kind.NEW
            PulseAbi.SUBSCRIPTION_EVENT_REMOVE -> PulseEventBatch.Kind.REMOVE
            else -> PulseEventBatch.Kind.CHANGE
        }
        pendingEvents.add(PulseEventBatch.Event(handle, reported))
        eventsTaken.incrementAndGet()
        // One answer in flight at a time. Events arriving while it runs wait in
        // the queue and are answered together by the next one, which is what
        // turns a drag of sixty events a second into a read per batch.
        if (!drainScheduled.compareAndSet(false, true)) return
        runCatching { dispatch.execute { answerEvents() } }
            .onFailure { drainScheduled.set(false) }
    }

    /**
     * Everything queued since the last answer, reduced and told. On [dispatch].
     *
     * The flag is cleared before the queue is taken, so an event that lands
     * after the take schedules an answer of its own rather than waiting for one
     * that has already looked.
     */
    private fun answerEvents() {
        drainScheduled.set(false)
        val batch = generateSequence { pendingEvents.poll() }.toList()
        if (batch.isEmpty()) return
        val snapshot = listeners.toList()
        if (snapshot.isEmpty()) return
        for (told in PulseEventBatch.reduce(batch)) {
            // Each outcome on its own: a read that throws costs that one event,
            // not the rest of the batch behind it, a Gone among them.
            val streamEvent = runCatching {
                when (told.outcome) {
                    PulseEventBatch.Outcome.GONE -> StreamEvent.Gone(told.handle.id())
                    // A stream gone by the time it is read is not reported here.
                    // Its removal is in the same batch or the next one.
                    PulseEventBatch.Outcome.APPEARED -> streamNow(told.handle)?.let(StreamEvent::Appeared)
                    PulseEventBatch.Outcome.CHANGED -> streamNow(told.handle)?.let(StreamEvent::Changed)
                }
            }.onFailure { log.debug("could not read {} for its event: {}", told.handle.id(), it.message) }
                .getOrNull() ?: continue
            snapshot.forEach { listener ->
                runCatching { listener(streamEvent) }
                    .onFailure { log.warn("stream listener threw: {}", it.message) }
            }
        }
    }

    // -- internals --------------------------------------------------------------

    /** One row as the callback read it, before the device index has a name. */
    private class Row(
        val handle: PulseStreamHandle,
        val deviceIndex: Int,
        val applicationName: String?,
        val applicationId: String?,
        val iconName: String?,
        val mediaName: String?,
        val role: MediaRole?,
        /** The loudest channel, held to full. The balance and a volume past full are only in [levels]. */
        val volume: Float,
        /** Every channel on the server's own scale, or null while the server has none to tell. */
        val levels: List<Int>?,
        val muted: Boolean,
        val active: Boolean,
        val ours: Boolean,
        /** What [OwnStreams] calls it, or null for somebody else's. */
        val ownName: String?,
        val memory: StreamMemory,
    ) {
        val direction: StreamDirection get() = handle.direction
    }

    private fun Row.toStream() = AudioStream(
        id = handle.id(),
        applicationName = applicationName,
        applicationId = applicationId,
        iconName = iconName,
        mediaName = mediaName,
        mediaRole = role,
        device = deviceNames(direction)[deviceIndex]?.let { DeviceId(it) },
        volume = volume,
        muted = muted,
        active = active,
        isOurs = ours,
        direction = direction,
    )

    private fun deviceNames(direction: StreamDirection): Map<Int, String> = when (direction) {
        StreamDirection.PLAYBACK -> sinkNames
        StreamDirection.CAPTURE -> sourceNames
    }

    /** The loudest channel, which is what a mixer slider shows. */
    private fun readVolume(cvolume: MemorySegment): Float {
        val raw = lib.handle("pa_cvolume_max").invokeExact(cvolume) as Int
        return (lib.handle("pa_sw_volume_to_linear").invokeExact(raw) as Double)
            .toFloat().coerceIn(0f, 1f)
    }

    private fun channelsOf(cvolume: MemorySegment): Int =
        cvolume.get(ValueLayout.JAVA_BYTE, PulseAbi.CVOLUME_CHANNELS).toInt() and 0xFF

    /**
     * The whole `pa_cvolume`, which is what a restore sends back.
     *
     * [readVolume] answers with one number for a slider, and that number has
     * lost the balance between the channels and everything above 100 percent.
     * Null for a volume of no channels, which something that has only just
     * appeared can carry and which there is nothing to go back to.
     */
    private fun copyOf(cvolume: MemorySegment): ByteArray? =
        if (channelsOf(cvolume) == 0) null else cvolume.toArray(ValueLayout.JAVA_BYTE)

    /** The same for a stream, channel by channel. */
    private fun levelsOf(cvolume: MemorySegment): List<Int>? = channelsOf(cvolume).takeIf { it > 0 }?.let { channels ->
        List(channels) { cvolume.get(ValueLayout.JAVA_INT, PulseAbi.CVOLUME_VALUES + it * Int.SIZE_BYTES) }
    }

    private fun foundVolume(call: Arena, found: ByteArray): MemorySegment {
        val cvolume = call.allocate(PulseAbi.CVOLUME_SIZE, 4)
        MemorySegment.copy(found, 0, cvolume, ValueLayout.JAVA_BYTE, 0L, found.size)
        return cvolume
    }

    /** One level on every channel, which is what a setter sends. */
    private fun flatVolume(call: Arena, channels: Int, volume: Float): MemorySegment {
        val cvolume = call.allocate(PulseAbi.CVOLUME_SIZE, 4)
        val level = lib.handle("pa_sw_volume_from_linear")
            .invokeExact(volume.coerceIn(0f, 1f).toDouble()) as Int
        lib.handle("pa_cvolume_set").invokeExact(cvolume, channels, level) as MemorySegment
        return cvolume
    }

    private fun prop(proplist: MemorySegment, key: String): String? {
        if (proplist.address() == 0L) return null
        return Arena.ofConfined().use { call ->
            (lib.handle("pa_proplist_gets").invokeExact(proplist, call.allocateUtf8(key)) as MemorySegment)
                .readCString()
        }
    }

    private fun roleOf(proplist: MemorySegment): MediaRole? {
        val name = prop(proplist, PulseAbi.PROP_MEDIA_ROLE) ?: prop(proplist, OwnProperties.MEDIA_ROLE)
        return MediaRole.entries.firstOrNull { it.wireName.equals(name, ignoreCase = true) }
    }

    /**
     * PulseAudio says on the stream itself what it goes by. pipewire-pulse says
     * what PulseAudio would, which is the role where there is one, and whether
     * its session manager goes by that is not to be learned here.
     */
    private fun memoryOf(handle: PulseStreamHandle, proplist: MemorySegment): StreamMemory {
        val memory = StreamMemory.of(handle.id(), handle.direction) { prop(proplist, it) }
        return prop(proplist, PulseAbi.PROP_STREAM_RESTORE_ID)?.let { memory.copy(role = it) } ?: memory
    }

    /**
     * Stamp the round trip about to be issued, and hand back the token it
     * travels as. The caller holds [roundTrip] and the mainloop lock.
     *
     * Counted from one, so the token is never the null pointer a caller that
     * forgot to pass it would send.
     */
    private fun beginRoundTrip(): MemorySegment {
        currentGeneration = generation.incrementAndGet()
        return MemorySegment.ofAddress(currentGeneration)
    }

    /**
     * Whether a reply belongs to the round trip now waiting.
     *
     * False for a reply to one that was abandoned, which is the whole of the
     * guard: the server finishes an operation whether or not anybody is still
     * listening, and answering with it would end somebody else's wait.
     */
    private fun ours(userData: MemorySegment): Boolean = userData.address() == currentGeneration

    private inline fun awaitFlag(done: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + INTROSPECT_TIMEOUT_NANOS
        while (!done()) {
            val state = lib.handle("pa_context_get_state").invokeExact(pulse.context) as Int
            if (state != PulseAbi.CONTEXT_READY) return false
            if (System.nanoTime() > deadline) {
                log.warn("introspection timed out")
                return false
            }
            pulse.await()
        }
        return true
    }

    private fun resolveDeviceName(direction: StreamDirection, index: Int) {
        val symbol = when (direction) {
            StreamDirection.PLAYBACK -> "pa_context_get_sink_info_by_index"
            StreamDirection.CAPTURE -> "pa_context_get_source_info_by_index"
        }
        val stub = when (direction) {
            StreamDirection.PLAYBACK -> sinkStub
            StreamDirection.CAPTURE -> sourceStub
        }
        pulse.locked {
            deviceLookupComplete = false
            val op = lib.handle(symbol)
                .invokeExact(pulse.context, index, stub, beginRoundTrip()) as MemorySegment
            if (op.address() == 0L) return@locked
            pulse.releaseOperation(op)
            awaitFlag { deviceLookupComplete }
        }
    }

    /**
     * Name every sink that exists now, before the first enumeration.
     *
     * Waited on rather than fired and forgotten: the first `streams()` call
     * otherwise reports a null device for every row, which is indistinguishable
     * from a backend that cannot tell.
     */
    private fun primeDeviceNames() {
        roundTrip.withLock {
            listOf(
                "pa_context_get_sink_info_list" to sinkStub,
                "pa_context_get_source_info_list" to sourceStub,
            ).forEach { (symbol, stub) ->
                pulse.locked {
                    deviceLookupComplete = false
                    val op = lib.handle(symbol)
                        .invokeExact(pulse.context, stub, beginRoundTrip()) as MemorySegment
                    if (op.address() == 0L) return@locked
                    pulse.releaseOperation(op)
                    awaitFlag { deviceLookupComplete }
                }
            }
        }
    }

    private fun installStubs() {
        sinkInputStub = PulseShapes.MIXER_SINK_INPUT.stub(this, lib.arena)
        sourceOutputStub = PulseShapes.MIXER_SOURCE_OUTPUT.stub(this, lib.arena)
        sinkStub = PulseShapes.MIXER_SINK.stub(this, lib.arena)
        sourceStub = PulseShapes.MIXER_SOURCE.stub(this, lib.arena)
        cardStub = PulseShapes.MIXER_CARD.stub(this, lib.arena)
        subscribeStub = PulseShapes.MIXER_SUBSCRIBE.stub(this, lib.arena)
        monitorStub = PulseShapes.MIXER_MONITOR_SINK.stub(this, lib.arena)
        moduleIndexStub = PulseShapes.MIXER_MODULE_INDEX.stub(this, lib.arena)
        successStub = PulseShapes.MIXER_CONTROL_SUCCESS.stub(this, lib.arena)
    }

    private fun subscribe() {
        pulse.locked {
            lib.handle("pa_context_set_subscribe_callback")
                .invokeExact(pulse.context, subscribeStub, MemorySegment.NULL) as Unit
            val mask = PulseAbi.SUBSCRIPTION_MASK_SINK_INPUT or PulseAbi.SUBSCRIPTION_MASK_SOURCE_OUTPUT
            val op = lib.handle("pa_context_subscribe").invokeExact(
                pulse.context, mask, MemorySegment.NULL, MemorySegment.NULL,
            ) as MemorySegment
            pulse.releaseOperation(op)
        }
    }

    internal companion object {
        private val log = LoggerFactory.getLogger("libsound.Mixer")

        private val OUR_PID = ProcessHandle.current().pid()

        /**
         * Only reached when a device could not be read before it is set, and a
         * server that cannot find it refuses the set as well. Stereo is the
         * least surprising thing to send where it does not.
         */
        private const val FALLBACK_CHANNELS = 2

        /** Not an error code of the server's, which are positive. */
        private const val NO_ANSWER = -1

        /** Several times what pipewire-pulse takes to hear of a volume after it has heard of a device. */
        private const val OVERTAKEN_NANOS = 10_000_000L

        /** By when a stream that is found on a device has been there for longer than that. */
        private const val PLACED_NANOS = 100_000_000L

        /** How long a stream without a device is taken for one that is about to get one. */
        private const val UNPLACED_NANOS = 1_000_000_000L

        private const val INTROSPECT_TIMEOUT_NANOS = 2_000_000_000L


        /** One round trip per poll while a device is on its way into the list or out of it. */
        private const val DEVICE_POLL_NANOS = 20_000_000L

        /** Long enough for a description, short enough not to be an argument list. */
        private const val MAX_DEVICE_NAME = 64

        /** What both servers put after a sink's name to name the source that carries it. */
        private const val MONITOR_SUFFIX = ".monitor"

        /** `PA_INVALID_INDEX`, which a sink input carries when it is not routed. */
        private const val INVALID_INDEX = -1

        /**
         * Open a mixer, or null where there is no sound server.
         *
         * Its own connection, not one shared with an output backend: they would
         * work on one, but a mixer subscribing to every stream event on the
         * connection a sink is writing through puts introspection traffic on the
         * path that carries audio timing.
         */
        fun openOrNull(applicationName: String): VolumeMixer? = connectOrNull(applicationName) {
            primeDeviceNames()
            deviceRows.values.forEach { devices.knownFromBefore(it.reading()) }
            subscribe()
        }

        /** One that is only written over, see [writer]. It lists nothing and hears of nothing. */
        private fun writerOrNull(applicationName: String): PulseMixer? = connectOrNull(applicationName) {}

        private fun connectOrNull(applicationName: String, prepare: PulseMixer.() -> Unit): PulseMixer? {
            val context = PulseContext.connectOrNull(applicationName) ?: return null
            return runCatching {
                PulseMixer(context, applicationName).apply {
                    installStubs()
                    prepare()
                }
            }.getOrElse {
                log.debug("mixer unavailable: {}", it.message)
                context.close()
                null
            }
        }
    }
}
