package dev.hivens.libsound.audio.wasapi

import dev.hivens.libsound.AudioCard
import dev.hivens.libsound.AudioStream
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.Capability
import dev.hivens.libsound.CardId
import dev.hivens.libsound.DeviceId
import dev.hivens.libsound.StreamEvent
import dev.hivens.libsound.StreamId
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.ignoringFailure
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Everyone else's audio on Windows, through `IAudioSessionManager2` -- which is
 * what the system volume mixer is itself built on, so what this lists is what a
 * user already sees in `sndvol`.
 *
 * ## What it puts back
 *
 * Windows remembers per-application volume across runs of that application, so
 * this is the one surface here that writes state outliving its process. Volume
 * and mute are recorded separately against the values they replaced, and [close]
 * restores whatever is still outstanding -- the same obligation, for the same
 * reason, as the libpulse mixer.
 *
 * ## What Windows will not do
 *
 * There is no public way to move one session to another device: routing is a
 * per-application setting the user makes in Settings, not something an
 * application may do to another. So [Capability.STREAM_ROUTING] is absent and
 * [moveTo] answers false rather than pretending, which is the whole point of
 * asking a capability before drawing a device menu on a mixer row.
 */
internal class WasapiMixer private constructor(
    private val com: WasapiCom,
    private val enumerator: MemorySegment,
) : VolumeMixer {

    private val log = LoggerFactory.getLogger("libsound.Mixer")

    private val closed = AtomicBoolean(false)

    private val listeners = CopyOnWriteArrayList<(StreamEvent) -> Unit>()

    /** Kept apart on purpose. See the libpulse mixer for why one snapshot is wrong. */
    private val originalVolumes = ConcurrentHashMap<String, Float>()
    private val originalMutes = ConcurrentHashMap<String, Boolean>()

    /**
     * One walk of the session list at a time.
     *
     * Each walk takes and releases a chain of COM interfaces, and two walks
     * interleaving would release each other's. The event thread enumerates on
     * every session notification while a consumer may be enumerating too, so
     * this is contended rather than theoretical.
     */
    private val roundTrip = ReentrantLock()

    /**
     * Sessions we hold a reference to, so their event objects stay registered.
     *
     * The Windows volume mixer holds the same references for the same reason: a
     * session control that is released stops reporting, and a mixer that only
     * learned about changes it made itself would show stale rows.
     */
    private val watched = ConcurrentHashMap<String, Watch>()

    /**
     * The sessions a listener has been told are there.
     *
     * Every event is worked out by laying a walk beside this, on [dispatch] and
     * nowhere else, so that they come in an order that makes sense whoever else
     * walks in the meantime. What the service reports is only the reason to
     * look: it names one session where several have come, and one that expired
     * may have a stream again by the time its turn comes.
     */
    private val told = HashSet<String>()

    private val nextToken = AtomicLong(1)

    private val dispatch = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "libsound-wasapi-mixer-events").apply { isDaemon = true }
    }

    private lateinit var sessionEventsVtable: MemorySegment
    private lateinit var sessionNotification: MemorySegment

    /** The manager the notification is registered on, released last. */
    private var registeredManager: MemorySegment = MemorySegment.NULL

    override val capabilities: Capabilities = Capabilities.of(
        Capability.STREAM_ENUMERATION,
        Capability.STREAM_CONTROL,
    )

    override val isOpen: Boolean get() = !closed.get()

    override fun streams(): List<AudioStream> {
        if (closed.get()) return emptyList()
        com.ensureComOnThisThread()
        return walk()
    }

    /** Every session with a stream in it. Asked again whether the mixer is open, under the lock a close takes. */
    private fun walk(): List<AudioStream> = roundTrip.withLock {
        if (closed.get()) return@withLock emptyList()
        runCatching { walkSessions() }.getOrElse { emptyList() }.also { letGoOfExpired(it) }
    }

    override fun setVolume(id: StreamId, volume: Float): Boolean {
        if (closed.get()) return false
        com.ensureComOnThisThread()
        val clamped = volume.coerceIn(0f, 1f)
        return roundTrip.withLock {
            // Again under the lock: close takes it to release everything a
            // setter would reach, and a setter that passed the check above
            // while close was running would otherwise walk freed interfaces.
            if (closed.get()) return@withLock false
            withVolumeOf(id.value) { simpleVolume ->
                // Read off the same interface the write goes through, so
                // recording what is about to be replaced costs no second walk.
                // A value that cannot be read is one restoreAll could not put
                // back, so the write is refused rather than made unrecorded.
                if (!originalVolumes.containsKey(id.value)) {
                    val was = masterVolumeOf(simpleVolume) ?: return@withVolumeOf false
                    originalVolumes.putIfAbsent(id.value, was)
                }
                writeVolume(simpleVolume, clamped)
            }
        }
    }

    override fun setMuted(id: StreamId, muted: Boolean): Boolean {
        if (closed.get()) return false
        com.ensureComOnThisThread()
        return roundTrip.withLock {
            if (closed.get()) return@withLock false
            withVolumeOf(id.value) { simpleVolume ->
                if (!originalMutes.containsKey(id.value)) {
                    val was = muteOf(simpleVolume) ?: return@withVolumeOf false
                    originalMutes.putIfAbsent(id.value, was)
                }
                writeMute(simpleVolume, muted)
            }
        }
    }

    /**
     * Always false. Windows exposes no way to move another application's session
     * to another device -- routing is the user's setting, not ours to change --
     * and [Capability.STREAM_ROUTING] says so before a caller reaches here.
     */
    override fun moveTo(id: StreamId, device: DeviceId): Boolean = false

    /**
     * The device half of a mixer, none of which is here yet.
     *
     * Windows does have an endpoint volume, and cards and ports have no
     * equivalent at all: what a user configures per device is a Settings page
     * rather than an interface another application drives. The Linux tier goes
     * first by design, and until the oracle has printed what the endpoint
     * interface needs, every one of these answers no rather than guessing.
     * Capability.DEVICE_VOLUME, DEVICE_PROFILES and VIRTUAL_DEVICES are absent
     * to say so before a caller gets here.
     */
    override fun setDeviceVolume(device: DeviceId, volume: Float): Boolean = false

    override fun setDeviceMuted(device: DeviceId, muted: Boolean): Boolean = false

    override fun setDefaultDevice(device: DeviceId): Boolean = false

    override fun cards(): List<AudioCard> = emptyList()

    override fun setCardProfile(card: CardId, profile: String): Boolean = false

    override fun setDevicePort(device: DeviceId, port: String): Boolean = false

    override fun createVirtualSink(name: String, channels: Int): DeviceId? = null

    override fun removeVirtualSink(id: DeviceId): Boolean = false

    override fun combineSinks(name: String, devices: List<DeviceId>): DeviceId? = null

    override fun restoreAll() {
        com.ensureComOnThisThread()
        roundTrip.withLock {
            // Each record goes with its own write and not before. A walk in the
            // middle lets go of sessions that owe nothing, and one whose record
            // was taken early would be among them. No setter can get between,
            // since it holds the same lock.
            originalVolumes.forEach { (id, volume) ->
                if (putBack(id, "volume") { writeVolume(it, volume) }) originalVolumes.remove(id)
            }
            originalMutes.forEach { (id, muted) ->
                if (putBack(id, "mute") { writeMute(it, muted) }) originalMutes.remove(id)
            }
        }
    }

    /** False where the session is not to be reached, which the next restore tries again. */
    private fun putBack(id: String, what: String, write: (MemorySegment) -> Boolean): Boolean {
        val done = runCatching { withVolumeOf(id, write) }.getOrDefault(false)
        if (!done) log.warn("could not restore the {} of {}, it is asked for again by the next restore", what, id)
        return done
    }

    /**
     * Set one session's volume. The event context is our own guid so that our
     * own change comes back through OnSimpleVolumeChanged marked as ours.
     * Passing null would make every change look like it came from elsewhere.
     */
    private fun writeVolume(simpleVolume: MemorySegment, volume: Float): Boolean = Arena.ofConfined().use { call ->
        com.method(simpleVolume, WasapiAbi.VOLUME_SET_MASTER, SHAPE_FLOAT_CONTEXT)
            .invokeExact(simpleVolume, volume, WasapiCom.guid(call, EVENT_CONTEXT)) as Int == WasapiAbi.S_OK
    }

    private fun writeMute(simpleVolume: MemorySegment, muted: Boolean): Boolean = Arena.ofConfined().use { call ->
        com.method(simpleVolume, WasapiAbi.VOLUME_SET_MUTE, SHAPE_INT_CONTEXT)
            .invokeExact(simpleVolume, if (muted) 1 else 0, WasapiCom.guid(call, EVENT_CONTEXT)) as Int ==
            WasapiAbi.S_OK
    }

    private fun masterVolumeOf(simpleVolume: MemorySegment): Float? = Arena.ofConfined().use { call ->
        val out = call.allocate(ValueLayout.JAVA_FLOAT)
        val hr = com.method(simpleVolume, WasapiAbi.VOLUME_GET_MASTER, SHAPE_OUT)
            .invokeExact(simpleVolume, out) as Int
        if (hr == WasapiAbi.S_OK) out.get(ValueLayout.JAVA_FLOAT, 0).coerceIn(0f, 1f) else null
    }

    private fun muteOf(simpleVolume: MemorySegment): Boolean? = Arena.ofConfined().use { call ->
        val out = call.allocate(I32)
        val hr = com.method(simpleVolume, WasapiAbi.VOLUME_GET_MUTE, SHAPE_OUT)
            .invokeExact(simpleVolume, out) as Int
        if (hr == WasapiAbi.S_OK) out.get(I32, 0) != 0 else null
    }

    override fun onStreamsChanged(handler: (StreamEvent) -> Unit): () -> Unit {
        // What is there already is not news to the first who asks.
        if (listeners.isEmpty()) {
            runCatching {
                dispatch.execute {
                    com.ensureComOnThisThread()
                    told.clear()
                    walk().mapTo(told) { it.id.value }
                }
            }.onFailure { log.debug("a listener after the mixer closed hears nothing") }
        }
        listeners.add(handler)
        return { listeners.remove(handler) }
    }

    /**
     * No meter on Windows yet, and the reason is the toolchain rather than the
     * platform.
     *
     * Windows has `IAudioMeterInformation` and it would answer this exactly.
     * mingw-w64 forward-declares the interface and defines neither its vtable
     * nor its identifier, so the oracle cannot print either -- and a GUID
     * written from memory is the one thing this library will not do.
     *
     * So [Capability.STREAM_METERING] is absent and the handler is never called.
     * A consumer that asks first leaves the meter out of the row instead of
     * drawing one that never moves.
     */
    override fun meter(id: StreamId, handler: (Float) -> Unit): () -> Unit = {}

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        listeners.clear()
        dispatch.shutdown()
        ignoringFailure { dispatch.awaitTermination(2, TimeUnit.SECONDS) }
        ignoringFailure { restoreAll() }
        ignoringFailure { unregisterAll() }
        // Under the walk lock. com.close() frees the arena holding the vtables
        // the audio service calls through, and a walk in flight is holding
        // interfaces from it.
        roundTrip.withLock {
            com.release(enumerator)
            com.close()
        }
    }

    // -- enumeration ----------------------------------------------------------

    /**
     * Walk every session on the default render endpoint.
     *
     * Every interface taken here is released here. COM has no scope and no
     * finaliser worth relying on, so a walk that returns early past a Release is
     * a leak on a path a mixer polls.
     */
    private fun walkSessions(): List<AudioStream> {
        val device = defaultRenderDevice() ?: return emptyList()
        try {
            val manager = activateSessionManager(device) ?: return emptyList()
            try {
                val sessions = sessionEnumerator(manager) ?: return emptyList()
                try {
                    return readSessions(sessions)
                } finally {
                    com.release(sessions)
                }
            } finally {
                com.release(manager)
            }
        } finally {
            com.release(device)
        }
    }

    private fun countOf(sessions: MemorySegment): Int = Arena.ofConfined().use { call ->
        val out = call.allocate(I32)
        val hr = com.method(sessions, WasapiAbi.SESSION_ENUM_GET_COUNT, SHAPE_OUT).invokeExact(sessions, out) as Int
        if (hr == WasapiAbi.S_OK) out.get(I32, 0).coerceAtLeast(0) else 0
    }

    private fun readSessions(sessions: MemorySegment): List<AudioStream> = Arena.ofConfined().use { call ->
        val count = countOf(sessions)
        val out = ArrayList<AudioStream>(count)
        for (index in 0 until count) {
            val controlOut = call.allocate(ADDR)
            val got = com.method(
                sessions, WasapiAbi.SESSION_ENUM_GET_SESSION,
                SHAPE_INT_CONTEXT,
            ).invokeExact(sessions, index, controlOut) as Int
            if (got != WasapiAbi.S_OK) continue
            val control = controlOut.get(ADDR, 0)
            if (control.address() == 0L) continue
            // Not released here when it becomes a watch: the event registration
            // is what keeps the session reporting, and it needs the reference.
            val stream = runCatching { readSession(control) }.getOrNull()
            if (stream == null) com.release(control)
            stream?.let(out::add)
        }
        return out
    }

    private fun readSession(control: MemorySegment): AudioStream? = Arena.ofConfined().use { call ->
        val control2 = com.queryInterface(control, WasapiAbi.IID_AUDIO_SESSION_CONTROL2) ?: return null
        try {
            val id = wideOut(call) { out ->
                com.method(
                    control2, WasapiAbi.SESSION_CONTROL2_GET_SESSION_INSTANCE_IDENTIFIER,
                    SHAPE_OUT,
                ).invokeExact(control2, out) as Int
            }?.ifBlank { null } ?: return null

            val state = stateOf(control)
            if (state == WasapiAbi.SESSION_STATE_EXPIRED) return null

            val processId = call.allocate(I32).let { out ->
                val hr = com.method(
                    control2, WasapiAbi.SESSION_CONTROL2_GET_PROCESS_ID,
                    SHAPE_OUT,
                ).invokeExact(control2, out) as Int
                if (hr == WasapiAbi.S_OK) out.get(I32, 0) else 0
            }
            val systemSounds = com.method(
                control2, WasapiAbi.SESSION_CONTROL2_IS_SYSTEM_SOUNDS,
                SHAPE_SELF,
            ).invokeExact(control2) as Int == WasapiAbi.S_OK

            val displayName = wideOut(call) { out ->
                com.method(
                    control, WasapiAbi.SESSION_CONTROL_GET_DISPLAY_NAME,
                    SHAPE_OUT,
                ).invokeExact(control, out) as Int
            }
            val iconPath = wideOut(call) { out ->
                com.method(
                    control, WasapiAbi.SESSION_CONTROL_GET_ICON_PATH,
                    SHAPE_OUT,
                ).invokeExact(control, out) as Int
            }

            var volume = 1f
            var muted = false
            com.queryInterface(control, WasapiAbi.IID_SIMPLE_AUDIO_VOLUME)?.let { simple ->
                try {
                    masterVolumeOf(simple)?.let { volume = it }
                    muteOf(simple)?.let { muted = it }
                } finally {
                    com.release(simple)
                }
            }

            val stream = AudioStream(
                id = StreamId(id),
                applicationName = when {
                    systemSounds -> SYSTEM_SOUNDS_NAME
                    !displayName.isNullOrBlank() -> displayName
                    else -> processName(processId)
                },
                iconName = iconPath?.ifBlank { null },
                device = null,
                volume = volume,
                muted = muted,
                active = state == WasapiAbi.SESSION_STATE_ACTIVE,
                isOurs = processId.toLong() == OUR_PID,
            )
            // Last, and after nothing that can throw: from here the control
            // belongs to the watch, and releasing it again in the caller's
            // failure path would be a double release COM does not survive.
            watch(id, control)
            return stream
        } finally {
            com.release(control2)
        }
    }

    /**
     * Hand one session's `ISimpleAudioVolume` to [body], through the control
     * its watch already holds. Caller holds [roundTrip].
     *
     * A slider drag calls this once per movement, and it used to walk the whole
     * session list twice per call: once to record the value about to be
     * replaced, once to find the session to write to. The watch is a counted
     * reference, so the object behind it cannot go away while it is held, and
     * [unwatch] gives it up under the same lock, so it cannot go away during the
     * call either. A session that has disconnected answers the write with an
     * error rather than with freed memory, and the setter reports false.
     *
     * An id no walk of this mixer has seen yet costs one walk, which watches
     * every session it lists, this one included.
     */
    private inline fun withVolumeOf(id: String, body: (MemorySegment) -> Boolean): Boolean {
        val watch = watched[id] ?: run {
            ignoringFailure { walkSessions() }
            watched[id]
        } ?: return false
        val simple = com.queryInterface(watch.control, WasapiAbi.IID_SIMPLE_AUDIO_VOLUME) ?: return false
        try {
            return body(simple)
        } finally {
            com.release(simple)
        }
    }

    // -- the COM chain ---------------------------------------------------------

    private fun defaultRenderDevice(): MemorySegment? = Arena.ofConfined().use { call ->
        val out = call.allocate(ADDR)
        val hr = com.method(
            enumerator, WasapiAbi.GET_DEFAULT_AUDIO_ENDPOINT,
            WasapiShapes.TWO_INTS_OUT,
        ).invokeExact(enumerator, WasapiAbi.E_RENDER, WasapiAbi.E_CONSOLE, out) as Int
        if (hr != WasapiAbi.S_OK) return null
        out.get(ADDR, 0).takeIf { it.address() != 0L }
    }

    private fun activateSessionManager(device: MemorySegment): MemorySegment? = Arena.ofConfined().use { call ->
        val out = call.allocate(ADDR)
        val hr = com.method(
            device, WasapiAbi.DEVICE_ACTIVATE,
            WasapiShapes.ACTIVATE,
        ).invokeExact(
            device, WasapiCom.guid(call, WasapiAbi.IID_AUDIO_SESSION_MANAGER2),
            WasapiAbi.CLSCTX_ALL, MemorySegment.NULL, out,
        ) as Int
        if (hr != WasapiAbi.S_OK) return null
        out.get(ADDR, 0).takeIf { it.address() != 0L }
    }

    private fun sessionEnumerator(manager: MemorySegment): MemorySegment? = Arena.ofConfined().use { call ->
        val out = call.allocate(ADDR)
        val hr = com.method(
            manager, WasapiAbi.SESSION_MANAGER_GET_SESSION_ENUMERATOR,
            SHAPE_OUT,
        ).invokeExact(manager, out) as Int
        if (hr != WasapiAbi.S_OK) return null
        out.get(ADDR, 0).takeIf { it.address() != 0L }
    }

    /** Read an out-parameter `LPWSTR` and free the shell's copy of it. */
    private inline fun wideOut(call: Arena, get: (MemorySegment) -> Int): String? {
        val out = call.allocate(ADDR)
        if (get(out) != WasapiAbi.S_OK) return null
        val pointer = out.get(ADDR, 0)
        return try {
            WasapiCom.readWide(pointer)
        } finally {
            com.coTaskMemFree(pointer)
        }
    }

    // -- events ---------------------------------------------------------------

    /** One session we hold open so its events keep arriving. */
    private class Watch(val control: MemorySegment, val events: MemorySegment, val token: Long)

    private fun watch(id: String, control: MemorySegment) {
        if (watched.containsKey(id)) {
            com.release(control)
            return
        }
        val token = nextToken.getAndIncrement()
        // Sixteen bytes from the shared arena, which cannot be freed piecewise,
        // so a session watched once costs them until the mixer closes. Kept
        // deliberately: freeing it would mean a per-watch arena closed right
        // after unregistering, and unregistering does not promise that a
        // callback already dispatched has returned. A few kilobytes over a long
        // session is the cheaper of the two mistakes.
        val instance = com.arena.allocate(INSTANCE_SIZE, 8)
        instance.set(ADDR, 0, sessionEventsVtable)
        instance.set(ValueLayout.JAVA_LONG, ADDR.byteSize(), token)
        tokens[token] = id

        val hr = com.method(
            control, WasapiAbi.SESSION_CONTROL_REGISTER_NOTIFICATION,
            SHAPE_OUT,
        ).invokeExact(control, instance) as Int
        if (hr != WasapiAbi.S_OK) {
            tokens.remove(token)
            com.release(control)
            return
        }
        watched[id] = Watch(control, instance, token)
    }

    /** token -> session id, so one shared vtable serves every watched session. */
    private val tokens = ConcurrentHashMap<Long, String>()

    /**
     * Undo one watch, exactly once.
     *
     * `remove` is the claim: whichever caller it returns the entry to owns the
     * teardown, and every other caller gets null and does nothing. Releasing
     * without claiming first let a disconnect arriving during teardown release
     * the same control the teardown was already releasing.
     *
     * Unregistering comes before releasing, and that order is the whole point.
     * A disconnected session is not a destroyed one -- a device change leaves
     * the object alive -- so a registration left behind outlives the arena that
     * holds its vtable, and the audio service then calls through freed memory.
     *
     * Under [roundTrip], because a setter reaches the session through this
     * watch's control, and releasing it in the middle of that call would free
     * the object the call is using. Never from inside a session callback: the
     * documentation for `IAudioSessionEvents` forbids both unregistering and
     * releasing a final reference there, and taking the lock there would be a
     * wait on a synchronization object, which it forbids as well.
     */
    private fun unwatch(id: String) = roundTrip.withLock {
        val watch = watched.remove(id) ?: return@withLock
        tokens.remove(watch.token)
        ignoringFailure {
            com.method(watch.control, WasapiAbi.SESSION_CONTROL_UNREGISTER_NOTIFICATION, SHAPE_OUT)
                .invokeExact(watch.control, watch.events) as Int
        }
        com.release(watch.control)
    }

    /**
     * Let go of the sessions a walk did not list because their last stream has
     * closed. Caller holds [roundTrip].
     *
     * The service goes on listing an expired session for as long as anybody
     * holds a reference to it, and a watch is one. It stays while a value of the
     * session's own is still to be put back.
     */
    private fun letGoOfExpired(listed: List<AudioStream>) {
        val live = listed.mapTo(HashSet()) { it.id.value }
        watched.filterKeys { it !in live && !originalVolumes.containsKey(it) && !originalMutes.containsKey(it) }
            .filterValues { stateOf(it.control) == WasapiAbi.SESSION_STATE_EXPIRED }
            .keys.forEach(::unwatch)
    }

    private fun stateOf(control: MemorySegment): Int = Arena.ofConfined().use { call ->
        val out = call.allocate(I32)
        val hr = com.method(control, WasapiAbi.SESSION_CONTROL_GET_STATE, SHAPE_OUT).invokeExact(control, out) as Int
        if (hr == WasapiAbi.S_OK) out.get(I32, 0) else WasapiAbi.SESSION_STATE_ACTIVE
    }

    private fun unregisterAll() {
        watched.keys.toList().forEach { unwatch(it) }
        tokens.clear()

        val manager = registeredManager
        registeredManager = MemorySegment.NULL
        if (manager.address() == 0L) return
        ignoringFailure {
            com.method(
                manager, WasapiAbi.SESSION_MANAGER_UNREGISTER_NOTIFICATION,
                SHAPE_OUT,
            ).invokeExact(manager, sessionNotification) as Int
        }
        com.release(manager)
    }

    // Public rather than internal, for the same reason as everywhere else here:
    // Kotlin mangles an internal name and findVirtual looks up what is written.

    /**
     * Hand back only the interfaces this object actually is.
     *
     * Answering yes to every identifier is the tempting shortcut and it is
     * unsafe: the shell queries a callback object for `IMarshal` and
     * `IAgileObject` when it decides how to deliver across an apartment, and a
     * yes there hands it a vtable with four or ten slots to call a marshaller's
     * methods through. The wrong function runs with the wrong signature, which
     * is the same class of failure as a wrong slot index.
     *
     * The two synthesised objects share one stub, so which one `self` is decides
     * which identifier is truthful for it.
     */
    fun onQueryInterface(self: MemorySegment, iid: MemorySegment, out: MemorySegment): Int = runCatching {
        val wanted = readGuid(iid)
        val isNotification = self.address() == sessionNotification.address()
        val mine = wanted == WasapiAbi.IID_UNKNOWN ||
            wanted == if (isNotification) WasapiAbi.IID_AUDIO_SESSION_NOTIFICATION else WasapiAbi.IID_AUDIO_SESSION_EVENTS
        if (!mine) return E_NOINTERFACE
        out.reinterpret(ADDR.byteSize()).set(ADDR, 0, self)
        WasapiAbi.S_OK
    }.getOrDefault(E_FAIL)

    /** A `GUID` back into the canonical text the ABI table stores. */
    private fun readGuid(iid: MemorySegment): String {
        val g = iid.reinterpret(16)
        val d1 = g.get(ValueLayout.JAVA_INT, 0).toUInt()
        val d2 = g.get(ValueLayout.JAVA_SHORT, 4).toUShort()
        val d3 = g.get(ValueLayout.JAVA_SHORT, 6).toUShort()
        val tail = (0 until 8).joinToString("") { "%02X".format(g.get(ValueLayout.JAVA_BYTE, 8L + it).toInt() and 0xFF) }
        return "%08X-%04X-%04X-%s-%s".format(d1.toInt(), d2.toInt(), d3.toInt(), tail.take(4), tail.drop(4))
    }

    /** The objects live in an arena we close on teardown, after unregistering. */
    fun onAddRef(unusedSelf: MemorySegment): Int = 1

    fun onRelease(unusedSelf: MemorySegment): Int = 1

    fun onSessionCreated(unusedSelf: MemorySegment, unusedControl: MemorySegment): Int {
        // The control handed over here belongs to the caller, and taking a reference
        // to it would need an AddRef this object cannot honour on teardown. The
        // walk picks the session up and watches it properly.
        look()
        return WasapiAbi.S_OK
    }

    fun onSimpleVolumeChanged(
        self: MemorySegment,
        unusedVolume: Float,
        unusedMuted: Int,
        unusedContext: MemorySegment,
    ): Int = changed(self)

    /**
     * A pause, a resume, or the last stream of the session closing, which is how
     * the service says that an application closed its channel or quit.
     */
    fun onStateChanged(self: MemorySegment, unusedState: Int): Int = changed(self)

    fun onSessionDisconnected(self: MemorySegment, unusedReason: Int): Int {
        // On our own thread, never here. This is the audio service's callback,
        // and its documentation says a client must not unregister or release
        // the final reference to a WASAPI object from inside one.
        idOf(self)?.let { id -> look { unwatch(id) } }
        return WasapiAbi.S_OK
    }

    fun onDisplayNameChanged(self: MemorySegment, unusedName: MemorySegment, unusedContext: MemorySegment): Int =
        changed(self)

    fun onIconPathChanged(self: MemorySegment, unusedPath: MemorySegment, unusedContext: MemorySegment): Int =
        changed(self)

    fun onChannelVolumeChanged(
        unusedSelf: MemorySegment,
        unusedCount: Int,
        unusedVolumes: MemorySegment,
        unusedChanged: Int,
        unusedContext: MemorySegment,
    ): Int = WasapiAbi.S_OK

    fun onGroupingParamChanged(
        unusedSelf: MemorySegment,
        unusedGroup: MemorySegment,
        unusedContext: MemorySegment,
    ): Int = WasapiAbi.S_OK

    private fun changed(self: MemorySegment): Int {
        idOf(self)?.let { look(changed = it) }
        return WasapiAbi.S_OK
    }

    private fun idOf(self: MemorySegment): String? =
        runCatching { tokens[self.reinterpret(INSTANCE_SIZE).get(ValueLayout.JAVA_LONG, ADDR.byteSize())] }.getOrNull()

    /**
     * Walk the sessions on our own thread and tell the listeners what is new.
     *
     * These arrive on a thread the audio service owns, and re-walking the list is
     * a chain of COM calls back into the service. Doing that from inside its own
     * callback is how a mixer deadlocks a system service rather than merely
     * itself.
     */
    private fun look(changed: String? = null, before: () -> Unit = {}) {
        runCatching {
            dispatch.execute {
                com.ensureComOnThisThread()
                before()
                if (listeners.isEmpty()) return@execute
                val rows = walk().associateBy { it.id.value }
                val gone = told - rows.keys
                val new = rows.keys - told
                told -= gone
                told += new
                gone.forEach { tell(StreamEvent.Gone(StreamId(it))) }
                new.forEach { tell(StreamEvent.Appeared(rows.getValue(it))) }
                if (changed != null && changed !in new) rows[changed]?.let { tell(StreamEvent.Changed(it)) }
            }
        }.onFailure { log.debug("stream event dropped, dispatcher is shut down") }
    }

    private fun tell(event: StreamEvent) = listeners.forEach { listener ->
        runCatching { listener(event) }.onFailure { log.warn("stream listener threw: {}", it.message) }
    }

    // -- building the synthesised objects --------------------------------------

    private fun installNotifications() {
        val linker = Linker.nativeLinker()
        val lookup = MethodHandles.lookup()
        val arena = com.arena

        val refCount = MethodType.methodType(Int::class.javaPrimitiveType, MemorySegment::class.java)

        val queryInterface = WasapiShapes.SESSION_EVENTS[0].stub(this, arena)
        val addRef = WasapiShapes.SESSION_EVENTS[1].stub(this, arena)
        val release = WasapiShapes.SESSION_EVENTS[2].stub(this, arena)

        // IAudioSessionEvents: one vtable, shared by every watched session. The
        // instance struct carries a token after its vtable pointer, which is how
        // a callback knows which session it is about without one stub set each.
        val events = arrayOfNulls<MemorySegment>(WasapiAbi.SESSION_EVENTS_VTABLE_SLOTS)
        events[WasapiAbi.QUERY_INTERFACE] = queryInterface
        events[WasapiAbi.ADD_REF] = addRef
        events[WasapiAbi.RELEASE] = release
        events[WasapiAbi.SESSION_EVENTS_ON_DISPLAY_NAME_CHANGED] =
            WasapiShapes.SESSION_EVENTS[3].stub(this, arena)
        events[WasapiAbi.SESSION_EVENTS_ON_ICON_PATH_CHANGED] =
            WasapiShapes.SESSION_EVENTS[4].stub(this, arena)
        events[WasapiAbi.SESSION_EVENTS_ON_SIMPLE_VOLUME_CHANGED] = WasapiShapes.SESSION_EVENTS[5].stub(this, arena)
        events[WasapiAbi.SESSION_EVENTS_ON_CHANNEL_VOLUME_CHANGED] = WasapiShapes.SESSION_EVENTS[6].stub(this, arena)
        events[WasapiAbi.SESSION_EVENTS_ON_GROUPING_PARAM_CHANGED] =
            WasapiShapes.SESSION_EVENTS[7].stub(this, arena)
        events[WasapiAbi.SESSION_EVENTS_ON_STATE_CHANGED] = WasapiShapes.SESSION_EVENTS[8].stub(this, arena)
        events[WasapiAbi.SESSION_EVENTS_ON_SESSION_DISCONNECTED] = WasapiShapes.SESSION_EVENTS[9].stub(this, arena)
        sessionEventsVtable = vtableOf(arena, events)

        // IAudioSessionNotification: one object, registered on one manager.
        val notify = arrayOfNulls<MemorySegment>(WasapiAbi.SESSION_NOTIFY_VTABLE_SLOTS)
        notify[WasapiAbi.QUERY_INTERFACE] = queryInterface
        notify[WasapiAbi.ADD_REF] = addRef
        notify[WasapiAbi.RELEASE] = release
        notify[WasapiAbi.SESSION_NOTIFY_ON_SESSION_CREATED] = WasapiShapes.SESSION_NOTIFICATION[0].stub(this, arena)
        val notifyInstance = arena.allocate(ADDR, 1)
        notifyInstance.set(ADDR, 0, vtableOf(arena, notify))
        sessionNotification = notifyInstance

        // The manager stays referenced for as long as the registration does:
        // unregistering needs the same object it was registered on.
        val device = defaultRenderDevice() ?: return
        try {
            val manager = activateSessionManager(device) ?: return
            val hr = com.method(
                manager, WasapiAbi.SESSION_MANAGER_REGISTER_NOTIFICATION,
                SHAPE_OUT,
            ).invokeExact(manager, sessionNotification) as Int
            if (hr == WasapiAbi.S_OK) {
                registeredManager = manager
                // The service discards what it would report until the list has
                // been counted once, on the manager that is listening.
                sessionEnumerator(manager)?.let { sessions ->
                    ignoringFailure { countOf(sessions) }
                    com.release(sessions)
                }
            } else {
                log.info("session notifications unavailable: 0x{}", Integer.toHexString(hr))
                com.release(manager)
            }
        } finally {
            com.release(device)
        }
    }

    private fun vtableOf(arena: Arena, slots: Array<MemorySegment?>): MemorySegment {
        // Every slot filled: a short vtable means the service calls through
        // whatever memory happens to follow it.
        val vtable = arena.allocate(ADDR, slots.size.toLong())
        slots.forEachIndexed { index, stub ->
            vtable.setAtIndex(ADDR, index.toLong(), checkNotNull(stub) { "vtable slot $index unfilled" })
        }
        return vtable
    }

    /**
     * The image name of the process behind a session, which is what the system
     * mixer falls back to and what the libpulse mixer reports as
     * `application.process.binary`. Most applications set no display name at
     * all, so without this every row would be blank.
     */
    private fun processName(processId: Int): String? {
        if (processId == 0) return null
        return runCatching {
            Arena.ofConfined().use { call ->
                val handle = kernel32("OpenProcess", WasapiShapes.OPEN_PROCESS)
                    .invokeExact(PROCESS_QUERY_LIMITED_INFORMATION, 0, processId) as MemorySegment
                if (handle.address() == 0L) return null
                try {
                    val size = call.allocate(I32)
                    size.set(I32, 0, MAX_PATH_CHARS)
                    val buffer = call.allocate(MAX_PATH_CHARS * 2L, 2)
                    val ok = kernel32(
                        "QueryFullProcessImageNameW",
                        WasapiShapes.PROCESS_IMAGE_NAME,
                    ).invokeExact(handle, 0, buffer, size) as Int
                    if (ok == 0) return null
                    WasapiCom.readWide(buffer)?.substringAfterLast('\\')?.removeSuffix(".exe")?.ifBlank { null }
                } finally {
                    ignoringFailure { kernel32("CloseHandle", SHAPE_SELF).invokeExact(handle) as Int }
                }
            }
        }.getOrNull()
    }

    /**
     * A kernel32 function, linked the first time it is asked for and kept.
     *
     * Three of them run for every session on every walk, and a walk runs on
     * every slider movement, so linking them per call was a kilobyte and more
     * per function per session: see [dev.hivens.libsound.audio.Downcalls]. Each
     * name has one shape, so the name is the key.
     */
    private fun kernel32(name: String, descriptor: FunctionDescriptor): MethodHandle =
        kernel32Calls[name] ?: kernel32Calls.computeIfAbsent(name) {
            Linker.nativeLinker().downcallHandle(
                kernel32Lookup.find(name).orElseThrow { IllegalStateException("kernel32 has no $name") },
                descriptor,
            )
        }

    private val kernel32Calls = ConcurrentHashMap<String, MethodHandle>()

    private val kernel32Lookup: SymbolLookup by lazy {
        SymbolLookup.libraryLookup("kernel32.dll", com.arena)
    }

    internal companion object {
        private val log = LoggerFactory.getLogger("libsound.Mixer")

        private val ADDR = ValueLayout.ADDRESS
        private val I32 = ValueLayout.JAVA_INT

        // The shapes a walk and a setter call through, built once. Every COM
        // call here used to build its descriptor inline, which is most of what
        // a bound call still allocated: see Downcalls.bound.

        /** `HRESULT f(this)`. */
        private val SHAPE_SELF = WasapiShapes.SELF

        /** `HRESULT f(this, out)`, and every other method of one pointer argument. */
        private val SHAPE_OUT = WasapiShapes.OUT

        /** `HRESULT f(this, int, pointer)`: SetMute with its context, GetSession with its out. */
        private val SHAPE_INT_CONTEXT = WasapiShapes.INT_OUT

        /** `HRESULT SetMasterVolume(this, float, context)`. */
        private val SHAPE_FLOAT_CONTEXT = WasapiShapes.FLOAT_CONTEXT

        private val OUR_PID = ProcessHandle.current().pid()

        /** `{ vtable*, token }` -- the token is how one vtable serves many sessions. */
        private const val INSTANCE_SIZE = 16L

        private const val E_FAIL = 0x8000_4005.toInt()

        /** What a COM object answers for an interface it is not. */
        private const val E_NOINTERFACE = 0x8000_4002.toInt()

        private const val PROCESS_QUERY_LIMITED_INFORMATION = 0x1000

        /** Matched to [WasapiCom.MAX_WIDE_BYTES], since a longer buffer could not be read anyway. */
        private const val MAX_PATH_CHARS = 2_048

        private const val SYSTEM_SOUNDS_NAME = "System Sounds"

        /**
         * Ours to choose rather than a system value: an event context is any
         * guid the caller invents. Stamped on every change we make so that our
         * own change arrives back through OnSimpleVolumeChanged identifiable as
         * ours. A null context would make every change look like somebody
         * else's.
         */
        private const val EVENT_CONTEXT = "6F3A1B4C-2E5D-4A87-9C10-1B7E9D4A5C22"

        /** Open a mixer, or null anywhere that is not a Windows with an audio service. */
        fun openOrNull(): VolumeMixer? {
            val com = WasapiCom.loadOrNull() ?: return null
            return runCatching {
                com.ensureComOnThisThread()
                val enumerator = Arena.ofConfined().use { call ->
                    val out = call.allocate(ADDR)
                    val hr = com.handle("CoCreateInstance").invokeExact(
                        WasapiCom.guid(call, WasapiAbi.CLSID_MM_DEVICE_ENUMERATOR),
                        MemorySegment.NULL, WasapiAbi.CLSCTX_ALL,
                        WasapiCom.guid(call, WasapiAbi.IID_MM_DEVICE_ENUMERATOR), out,
                    ) as Int
                    if (hr != WasapiAbi.S_OK) throw IllegalStateException("CoCreateInstance: 0x${Integer.toHexString(hr)}")
                    out.get(ADDR, 0)
                }
                if (enumerator.address() == 0L) throw IllegalStateException("no device enumerator")
                runCatching { WasapiMixer(com, enumerator).apply { installNotifications() } }
                    .getOrElse { failure ->
                        // The enumerator belongs to nobody once construction
                        // fails, and closing the arena frees our own memory
                        // rather than the shell's reference to its object.
                        com.release(enumerator)
                        throw failure
                    }
            }.getOrElse {
                log.debug("Windows mixer unavailable: {}", it.message)
                com.close()
                null
            }
        }
    }
}
