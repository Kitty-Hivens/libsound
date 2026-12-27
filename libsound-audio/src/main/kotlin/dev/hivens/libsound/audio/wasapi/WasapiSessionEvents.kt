package dev.hivens.libsound.audio.wasapi

import dev.hivens.libsound.audio.ignoringFailure
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Hears a person move or mute the slider of a session one of our sinks plays in.
 *
 * One for each backend, with a mark of its own on the changes it makes: two
 * backends of a process may share a session, and a change by one of them is
 * news to the other.
 */
internal class WasapiSessionEvents(private val com: WasapiCom) {

    /** One session being listened to. Given back to [unregister]. */
    class Registration(val control: MemorySegment, val instance: MemorySegment, val token: Long)

    private val mark = UUID.randomUUID().toString().uppercase()

    /**
     * The event context that goes with every change made here.
     *
     * Never freed, because the service is documented to hand the pointer to
     * whoever listens and not to copy what it points at.
     */
    val context: MemorySegment = WasapiCom.guid(Arena.global(), mark)

    /**
     * Null where the service refuses. What it answers says nothing about whether
     * it will ever call: wine takes a listener and never does.
     *
     * [onChange] is told that the volume or the mute is another and not which,
     * because by the time anybody acts on it both may be another again.
     */
    fun register(control: MemorySegment, onChange: () -> Unit): Registration? {
        val (token, instance) = WasapiSessionListener.instance(mark, onChange)
        val taken = runCatching {
            com.method(control, WasapiAbi.SESSION_CONTROL_REGISTER_NOTIFICATION, WasapiShapes.OUT)
                .invokeExact(control, instance) as Int == WasapiAbi.S_OK
        }.getOrDefault(false)
        if (taken) return Registration(control, instance, token)
        WasapiSessionListener.forget(token)
        return null
    }

    /** Before the session control is released, and never from inside a callback. */
    fun unregister(registration: Registration) {
        WasapiSessionListener.forget(registration.token)
        ignoringFailure {
            com.method(registration.control, WasapiAbi.SESSION_CONTROL_UNREGISTER_NOTIFICATION, WasapiShapes.OUT)
                .invokeExact(registration.control, registration.instance) as Int
        }
    }
}

/**
 * The `IAudioSessionEvents` the audio service calls, for every backend of the
 * process.
 *
 * One vtable for every session, with a token after the pointer to it in each
 * instance. Neither is ever freed: nothing says that a callback on its way has
 * returned by the time a listener is unregistered, and sixteen bytes for an
 * open is the cheaper mistake.
 *
 * Everything here runs on the service's thread, where a client may neither wait
 * nor let go of anything, so a listener hands its work on.
 */
internal object WasapiSessionListener {

    private class Listener(val mark: String, val onChange: () -> Unit)

    private val listeners = ConcurrentHashMap<Long, Listener>()

    private val nextToken = AtomicLong(1)

    private val vtable: MemorySegment by lazy {
        val slots = WasapiShapes.SINK_SESSION_EVENTS
        check(slots.size == WasapiAbi.SESSION_EVENTS_VTABLE_SLOTS) { "a vtable of ${slots.size} slots" }
        Arena.global().allocate(ValueLayout.ADDRESS, slots.size.toLong()).also { table ->
            slots.forEachIndexed { index, slot ->
                table.setAtIndex(ValueLayout.ADDRESS, index.toLong(), slot.stub(this, Arena.global()))
            }
        }
    }

    /** An object for one session, and the token to [forget] it by. Changes that carry [mark] are not told. */
    fun instance(mark: String, onChange: () -> Unit): Pair<Long, MemorySegment> {
        val token = nextToken.getAndIncrement()
        val instance = Arena.global().allocate(INSTANCE_SIZE, 8)
        instance.set(ValueLayout.ADDRESS, 0, vtable)
        instance.set(ValueLayout.JAVA_LONG, TOKEN_OFFSET, token)
        listeners[token] = Listener(mark, onChange)
        return token to instance
    }

    fun forget(token: Long) {
        listeners.remove(token)
    }

    // Public rather than internal although nothing outside calls them: Kotlin
    // mangles an internal name and findVirtual looks up what is written.

    /** Only what this object is: see [WasapiMixer.onQueryInterface]. */
    fun onQueryInterface(self: MemorySegment, iid: MemorySegment, out: MemorySegment): Int = runCatching {
        val wanted = WasapiCom.readGuid(iid)
        val mine = wanted == WasapiAbi.IID_UNKNOWN || wanted == WasapiAbi.IID_AUDIO_SESSION_EVENTS
        out.reinterpret(ValueLayout.ADDRESS.byteSize())
            .set(ValueLayout.ADDRESS, 0, if (mine) self else MemorySegment.NULL)
        if (mine) WasapiAbi.S_OK else E_NOINTERFACE
    }.getOrDefault(E_FAIL)

    /** Nothing here is ever freed, so nobody has to count. */
    fun onAddRef(unusedSelf: MemorySegment): Int = 1

    fun onRelease(unusedSelf: MemorySegment): Int = 1

    fun onDisplayNameChanged(unusedSelf: MemorySegment, unusedName: MemorySegment, unusedContext: MemorySegment): Int =
        WasapiAbi.S_OK

    fun onIconPathChanged(unusedSelf: MemorySegment, unusedPath: MemorySegment, unusedContext: MemorySegment): Int =
        WasapiAbi.S_OK

    fun onSimpleVolumeChanged(self: MemorySegment, unusedVolume: Float, unusedMuted: Int, context: MemorySegment): Int {
        ignoringFailure {
            val listener = listeners[self.reinterpret(INSTANCE_SIZE).get(ValueLayout.JAVA_LONG, TOKEN_OFFSET)]
            val by = if (context.address() == 0L) null else WasapiCom.readGuid(context)
            if (listener != null && by != listener.mark) listener.onChange()
        }
        return WasapiAbi.S_OK
    }

    fun onChannelVolumeChanged(
        unusedSelf: MemorySegment,
        unusedCount: Int,
        unusedVolumes: MemorySegment,
        unusedChanged: Int,
        unusedContext: MemorySegment,
    ): Int = WasapiAbi.S_OK

    fun onGroupingParamChanged(unusedSelf: MemorySegment, unusedGroup: MemorySegment, unusedContext: MemorySegment): Int =
        WasapiAbi.S_OK

    fun onStateChanged(unusedSelf: MemorySegment, unusedState: Int): Int = WasapiAbi.S_OK

    fun onSessionDisconnected(unusedSelf: MemorySegment, unusedReason: Int): Int = WasapiAbi.S_OK

    private const val INSTANCE_SIZE = 16L
    private const val TOKEN_OFFSET = 8L
    private const val E_FAIL = 0x8000_4005.toInt()
    private const val E_NOINTERFACE = 0x8000_4002.toInt()
}
