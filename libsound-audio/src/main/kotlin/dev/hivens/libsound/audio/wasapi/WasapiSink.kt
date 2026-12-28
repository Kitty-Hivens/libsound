package dev.hivens.libsound.audio.wasapi

import dev.hivens.libsound.AudioException
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.Capability
import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.audio.GroupVolume
import dev.hivens.libsound.audio.GroupVolumes
import dev.hivens.libsound.audio.OwnStream
import dev.hivens.libsound.audio.SampleVolume
import dev.hivens.libsound.audio.identityOfVolume
import dev.hivens.libsound.audio.ignoringFailure
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * An [AudioSink] over WASAPI in shared mode.
 *
 * Better than the fallback in every dimension that matters here: `IAudioClock`
 * is a sample-accurate playhead, the system applies the volume, and
 * `IAudioSessionControl` gives the session the name a user sees instead of the
 * JVM's.
 *
 * ## Two volumes, and the mixer shows one of them
 *
 * Windows plays a stream at the product of its session's volume and its own.
 * A session is a row in the mixer and the row shows the session's.
 *
 * Every sink in no volume group plays in the session the process has by
 * default, so an application is one row however many streams it opens, and what
 * a person does to that row holds for all of them. It is theirs, and nothing
 * here writes to it: [setVolume] and [setMuted] of such a sink go to the stream
 * alone, through `IAudioStreamVolume`. Written to the session, a notification
 * that opens at full would put the music back to full with it.
 *
 * A volume group is a session of its own, and there the slider is the volume of
 * the group, through `ISimpleAudioVolume`.
 *
 * ## Two traps, both pinned in [WasapiAbi]
 *
 * `REFERENCE_TIME` counts hundreds of nanoseconds, so every duration here is a
 * factor of ten away from the microseconds it resembles. And without
 * `AUTOCONVERTPCM` the engine refuses any format but its own mix format, which
 * would leave this library owing the resampling it says it does not do.
 *
 * ## The reset that rewinds
 *
 * `IAudioClient::Reset` empties the buffer *and* restarts the audio clock at
 * zero. Taken literally that makes a flush rewind the playhead to the start of
 * the track -- the exact move a mastered clock cannot absorb, and the mirror of
 * JavaSound's flush, which jumps the other way. So the position reported here
 * is the clock's reading plus everything accumulated before the last reset. The
 * two backends need opposite corrections for the same reason: the contract
 * counts frames played since `open`, and neither platform's own counter does.
 */
internal class WasapiSink(
    private val com: WasapiCom,
    private val enumerator: MemorySegment,
    private val config: SinkConfig,
    private val baseCapabilities: Capabilities,
    /** The volume groups of the backend this sink came from. */
    private val volumes: GroupVolumes,
    private val sessionEvents: WasapiSessionEvents,
) : AudioSink, GroupVolume.Member {

    /** The slider this sink is under, or null where it has a volume of its own. */
    private val group: GroupVolume? = volumes.of(config)

    private val volumeHandlers = volumes.handlers()

    /** Where a hush turns this sink's session down. */
    private val ownStream = OwnStream()

    /**
     * Which session a sink in a group is in while it is open: the endpoint's and
     * the session's identifiers together, since each endpoint has its own.
     */
    @Volatile
    private var session: String? = null

    /** Our ear on the session, while a stream in a group is open. Under [interfaceLock]. */
    private var hearing: WasapiSessionEvents.Registration? = null

    private val log = LoggerFactory.getLogger("libsound.Wasapi")

    private val closed = AtomicBoolean(false)

    /**
     * The audio session of this sink's volume group, or null for the one the
     * process has by default.
     *
     * Worked out from the names, so every sink of the group arrives at the same
     * one.
     */
    private val sessionId: String? = config.volumeGroup?.let {
        UUID.nameUUIDFromBytes(checkNotNull(config.identityOfVolume).toByteArray()).toString()
    }

    /**
     * Held whenever a pointer below is dereferenced, and not merely while one
     * is assigned.
     *
     * The contract requires [close] to break a [write] that is in flight, so
     * the two run concurrently by design. Reading a pointer into a local and
     * calling through it afterwards is safe in the JavaSound sink, where the
     * local keeps a Java object alive. Here the local is an address and
     * `Release` is what decides whether the object behind it still exists.
     *
     * That is not a theoretical difference. Closing against four writers over
     * five hundred opens, on a Windows JVM under wine, took the process down
     * with `EXCEPTION_ACCESS_VIOLATION` inside `write` -- on the copy into the
     * buffer `IAudioRenderClient::GetBuffer` had handed back, from a render
     * client released underneath it. The same run against the code below
     * survives every round.
     */
    private val interfaceLock = Any()

    // Every one of these is a COM interface pointer, released in reverse order.
    private var device = MemorySegment.NULL
    private var client = MemorySegment.NULL
    private var render = MemorySegment.NULL
    private var clock = MemorySegment.NULL
    private var sessionControl = MemorySegment.NULL

    /** The slider of the group's session. A sink in no group never has it. */
    private var simpleVolume = MemorySegment.NULL

    /** The volume of this stream alone. A sink in a group never has it. */
    private var streamVolume = MemorySegment.NULL

    /**
     * The calls a running stream makes on every write and every position read,
     * bound to this stream's interfaces once at open rather than looked up for
     * each call. The write loop makes three of them per chunk. Published and
     * cleared with the pointers they were bound to, under [interfaceLock].
     */
    private var paddingCall: MethodHandle? = null
    private var getBufferCall: MethodHandle? = null
    private var releaseBufferCall: MethodHandle? = null
    private var positionCall: MethodHandle? = null
    private var streamLatencyCall: MethodHandle? = null

    /**
     * What this sink turned out to be able to do, not what the backend hoped.
     *
     * The volume and session interfaces are asked for when the stream opens and
     * an endpoint may refuse either. Reporting them from a constant meant a sink
     * that never got its volume interface still claimed STREAM_VOLUME, and
     * setVolume then returned quietly while volume() echoed the value back --
     * the discovered-by-failing case this enum exists to prevent.
     *
     * Recomputed on each open, because an endpoint that refused once need not
     * refuse the next one.
     */
    @Volatile
    private var openCapabilities: Capabilities = baseCapabilities

    override val capabilities: Capabilities get() = openCapabilities

    @Volatile
    private var openFormat: AudioFormat? = null

    @Volatile
    private var bufferFrames = 0

    /** Ticks per second of the device clock, which frames are derived through. */
    @Volatile
    private var clockFrequency = 0L

    /**
     * Frames played before the most recent [flush].
     *
     * `Reset` restarts the device clock, so without this every seek would hand
     * a consumer a playhead at zero and re-anchor its clock to the start of the
     * track.
     */
    @Volatile
    private var positionBase = 0L

    /** The volume and the mute of a sink in no group, each null until somebody sets it. */
    @Volatile
    private var volumeValue: Float? = null

    @Volatile
    private var mutedValue: Boolean? = null

    @Volatile
    private var running = false

    override val format: AudioFormat? get() = openFormat

    override val isOpen: Boolean get() = client.address() != 0L && !closed.get()

    /**
     * Four of the five. The extensible form expresses them and `AUTOCONVERTPCM`
     * has the engine convert to its own mix format.
     *
     * It was S16LE alone, which was true of the plain `WAVEFORMATEX` this used
     * to write rather than of what Windows takes. Then it was all five, which
     * was one too many: the contract suite opened each encoding in turn and the
     * engine refused a 64-bit float outright, `AUTOCONVERTPCM` included. The
     * mix format is a 32-bit float and the conversion the flag performs does
     * not reach past it.
     *
     * Established against the audio engine the Windows job runs on rather than
     * against hardware, which is the only Windows this repository can reach on
     * its own. If a real device turns out to take one, this is where the
     * measurement goes, and the contract suite is what would show it: over-
     * claiming here is what it caught in the first place.
     */
    override val acceptedEncodings: Set<PcmEncoding> get() = ACCEPTED_ENCODINGS

    /**
     * The encoding, and whether every named position has a `SPEAKER_*` bit.
     *
     * The second half is what [Capability.CHANNEL_PLACEMENT] obliges: the mask
     * goes across with the format, so a layout naming a channel Windows has no
     * bit for cannot be carried honestly and is refused rather than sent with
     * the bit missing, which would leave the engine interleaving one channel
     * short of what was written.
     */
    override fun accepts(format: AudioFormat): Boolean =
        format.encoding in ACCEPTED_ENCODINGS &&
            (
                !format.layout.isSpecified ||
                    format.channels <= UNIVERSAL_CHANNELS ||
                    WasapiAbi.channelMaskOf(format.layout) != null
                )

    override fun open(format: AudioFormat) {
        if (closed.get()) throw AudioException("sink is closed")
        // AudioException rather than an argument check, because a consumer
        // walking a ladder catches what the contract promises.
        if (!accepts(format)) {
            if (format.encoding !in ACCEPTED_ENCODINGS) {
                throw AudioException("the audio engine does not take ${format.encoding}")
            }
            val position = format.layout.positions.firstOrNull { WasapiAbi.speakerBitOf(it) == null }
            throw AudioException(
                "Windows has no speaker bit for $position in ${format.layout}; " +
                    "send the same audio with an unspecified layout to take the engine's own ordering",
            )
        }
        com.ensureComOnThisThread()
        // While the old session is still there to be asked.
        hearSlider()
        releaseInterfaces()
        positionBase = 0
        holdEnumerator()

        try {
            openHeld(format)
        } finally {
            com.release(enumerator)
        }
    }

    /**
     * Keeps the enumerator for the length of an open. A backend that closes
     * meanwhile lets go of its own reference, having closed this sink first.
     */
    private fun holdEnumerator() = synchronized(interfaceLock) {
        if (closed.get()) throw AudioException("sink is closed")
        com.method(enumerator, WasapiAbi.ADD_REF, WasapiShapes.SELF).invokeExact(enumerator) as Int
    }

    private fun openHeld(format: AudioFormat) {
        Arena.ofConfined().use { call ->
            // Every interface taken on the way to a published sink, so that a
            // failure anywhere below gives all of it back. COM has no scope and
            // no finaliser worth relying on, and this path fails as a matter of
            // course: the contract suite opens every encoding in turn, the
            // engine refuses a 64-bit float, and each refusal used to leak a
            // device and a client.
            val taken = mutableListOf<MemorySegment>()
            try {
                val fresh = activateDevice(call).also(taken::add)
                val audioClient = activateClient(call, fresh).also(taken::add)
                initialiseClient(call, audioClient, format)

                val volumeInterface =
                    if (group != null) WasapiAbi.IID_SIMPLE_AUDIO_VOLUME else WasapiAbi.IID_AUDIO_STREAM_VOLUME
                val services = ServicePointers(
                    render = service(call, audioClient, WasapiAbi.IID_AUDIO_RENDER_CLIENT, "IAudioRenderClient")
                        .also(taken::add),
                    clock = service(call, audioClient, WasapiAbi.IID_AUDIO_CLOCK, "IAudioClock")
                        .also(taken::add),
                    // The last two are conveniences, not requirements: a stream
                    // without a volume interface still plays. Their absence is
                    // reported through the capability set, never by refusing to
                    // open.
                    volume = serviceOrNull(call, audioClient, volumeInterface)
                        ?.also(taken::add),
                    session = serviceOrNull(call, audioClient, WasapiAbi.IID_AUDIO_SESSION_CONTROL)
                        ?.also(taken::add),
                )

                publishing {
                    // Asked again under the lock a close takes. One that ran
                    // since the first line found nothing to release, and would
                    // leave this stream playing with nobody to end it.
                    if (closed.get()) throw AudioException("sink is closed")
                    services.session?.let(com::sessionInstance)?.let(ownStream::plays)
                    // Read before the fields are published, because both of
                    // these throw and what they would leave behind is a sink
                    // holding interfaces it has not taken ownership of yet.
                    val buffer = readBufferSize(call, audioClient)
                    val frequency = readClockFrequency(call, services.clock)

                    device = fresh
                    client = audioClient
                    render = services.render
                    clock = services.clock
                    val volume = services.volume ?: MemorySegment.NULL
                    if (group != null) simpleVolume = volume else streamVolume = volume
                    sessionControl = services.session ?: MemorySegment.NULL
                    paddingCall = com.method(audioClient, WasapiAbi.CLIENT_GET_CURRENT_PADDING, HR_OUT)
                    getBufferCall = com.method(services.render, WasapiAbi.RENDER_GET_BUFFER, GET_BUFFER)
                    releaseBufferCall = com.method(services.render, WasapiAbi.RENDER_RELEASE_BUFFER, RELEASE_BUFFER)
                    positionCall = com.method(services.clock, WasapiAbi.CLOCK_GET_POSITION, GET_POSITION)
                    streamLatencyCall = com.method(audioClient, WasapiAbi.CLIENT_GET_STREAM_LATENCY, HR_OUT)
                    openCapabilities = Capabilities(
                        buildSet {
                            addAll(baseCapabilities.supported)
                            if (services.volume == null) {
                                remove(Capability.STREAM_VOLUME)
                                if (group != null) remove(Capability.VOLUME_GROUPS)
                            }
                            if (services.session == null) remove(Capability.STREAM_IDENTITY)
                        },
                    )
                    bufferFrames = buffer
                    clockFrequency = frequency
                    openFormat = format
                    // Handed over. From here releaseInterfaces owns them, and
                    // the unwind below must not release them a second time.
                    taken.clear()

                    // Inside the same section that published the pointers: naming
                    // the session and starting the device dereference them, and a
                    // close arriving between the publish and the start would have
                    // released them out from under both.
                    try {
                        nameTheSession(call)
                        session = sessionId?.let { com.deviceId(fresh)?.plus(it) }
                        arriveAtVolume()
                        if (group != null && sessionControl.address() != 0L) {
                            hearing = sessionEvents.register(sessionControl) { volumes.later(::hearSlider) }
                        }
                        // The contract's first rule: open starts the device.
                        hr(callClient(WasapiAbi.CLIENT_START), "IAudioClient::Start")
                        running = true
                    } catch (failure: Throwable) {
                        // An open that failed leaves nothing open, and nothing in
                        // the volume group.
                        openFormat = null
                        running = false
                        releaseInterfaces()
                        throw failure
                    }
                }
            } finally {
                // Reverse order of acquisition, the way releaseInterfaces does
                // it: the services came out of the client, so they go first.
                taken.asReversed().forEach { com.release(it) }
            }
        }
        log.debug("stream open: {} buffer={} frames, clock={} Hz", format, bufferFrames, clockFrequency)
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        val format = openFormat ?: throw AudioException("write before open")
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "range $offset..${offset + length} outside array of ${data.size}"
        }
        require(length % format.bytesPerFrame == 0) {
            "length ($length) must be a whole number of frames (${format.bytesPerFrame})"
        }
        com.ensureComOnThisThread()

        var writtenFrames = 0L
        val totalFrames = format.framesIn(length.toLong())
        while (writtenFrames < totalFrames) {
            if (closed.get()) throw AudioException("sink closed while writing")
            var waitMillis = 0L
            // The COM work runs under the lock and the wait below does not. A
            // close is then delayed by one buffer round trip at most, and can
            // never land between reading a pointer and calling through it.
            synchronized(interfaceLock) {
                val renderClient = render
                val audioClient = client
                if (renderClient.address() == 0L || audioClient.address() == 0L) {
                    throw AudioException("write on a disconnected stream")
                }
                Arena.ofConfined().use { call ->
                    val padding = readPadding(call, audioClient)
                    val free = (bufferFrames - padding).coerceAtLeast(0)
                    if (free == 0) {
                        waitMillis = pollIntervalMillis(format)
                        return@use
                    }
                    val chunkFrames = minOf(free.toLong(), totalFrames - writtenFrames)
                    val bytes = (chunkFrames * format.bytesPerFrame).toInt()
                    val from = (offset + writtenFrames * format.bytesPerFrame).toInt()
                    val scaled = scaledHere(data, from, bytes, format)
                    val chunk = getBuffer(call, renderClient, chunkFrames.toInt()).reinterpret(bytes.toLong())
                    MemorySegment.copy(
                        scaled ?: data, if (scaled == null) from else 0,
                        chunk, ValueLayout.JAVA_BYTE, 0L, bytes,
                    )
                    ownStream.turnDown(chunk, bytes.toLong(), format)
                    releaseBuffer(renderClient, chunkFrames.toInt())
                    writtenFrames += chunkFrames
                }
            }
            // The pacing. WASAPI has no blocking write, so the wait is ours to
            // build: sleep a fraction of the buffer rather than spin, because a
            // busy loop here is a core burnt per stream. Outside the lock, so a
            // close does not queue behind it.
            if (waitMillis > 0) Thread.sleep(waitMillis)
        }
    }

    /**
     * The samples at this sink's own volume, or null where the stream has them
     * scaled by the system or there is nothing to scale. Caller holds
     * [interfaceLock].
     */
    private fun scaledHere(data: ByteArray, from: Int, bytes: Int, format: AudioFormat): ByteArray? {
        if (group != null || streamVolume.address() != 0L) return null
        val volume = ownVolume() ?: return null
        return data.copyOfRange(from, from + bytes)
            .also { SampleVolume.scale(it, 0, bytes, format.encoding, volume) }
    }

    override fun start() {
        com.ensureComOnThisThread()
        synchronized(interfaceLock) {
            if (running || client.address() == 0L) return
            hr(callClient(WasapiAbi.CLIENT_START), "IAudioClient::Start")
            running = true
        }
    }

    override fun stop() {
        com.ensureComOnThisThread()
        synchronized(interfaceLock) {
            if (!running || client.address() == 0L) return
            hr(callClient(WasapiAbi.CLIENT_STOP), "IAudioClient::Stop")
            running = false
        }
    }

    override fun flush() {
        com.ensureComOnThisThread()
        synchronized(interfaceLock) { flushLocked() }
    }

    /** Caller holds [interfaceLock]. */
    private fun flushLocked() {
        val audioClient = client
        if (audioClient.address() == 0L) return
        val wasRunning = running
        // Reset refuses a running client, so the stop is part of the operation
        // rather than something the caller has to remember.
        if (wasRunning) {
            hr(callClient(WasapiAbi.CLIENT_STOP), "IAudioClient::Stop")
            running = false
        }
        // Carry the playhead across the reset that is about to zero it.
        positionBase = framePosition()
        hr(callClient(WasapiAbi.CLIENT_RESET), "IAudioClient::Reset")
        if (wasRunning) {
            hr(callClient(WasapiAbi.CLIENT_START), "IAudioClient::Start")
            running = true
        }
    }

    override fun framePosition(): Long = synchronized(interfaceLock) {
        val audioClock = clock
        val format = openFormat ?: return 0L
        if (audioClock.address() == 0L || clockFrequency == 0L) return positionBase
        return Arena.ofConfined().use { call ->
            val out = call.allocate(ValueLayout.JAVA_LONG)
            val qpc = call.allocate(ValueLayout.JAVA_LONG)
            val getPosition = positionCall ?: com.method(audioClock, WasapiAbi.CLOCK_GET_POSITION, GET_POSITION)
            val result = getPosition.invokeExact(audioClock, out, qpc) as Int
            if (result != WasapiAbi.S_OK) return@use positionBase
            val ticks = out.get(ValueLayout.JAVA_LONG, 0)
            // Split so the multiplication cannot overflow: ticks are counted at
            // the device's own frequency and a long stream puts ticks * rate
            // past Long well before the position itself gets large.
            val whole = ticks / clockFrequency
            val remainder = ticks % clockFrequency
            positionBase + whole * format.sampleRate + remainder * format.sampleRate / clockFrequency
        }
    }

    /**
     * What is queued here plus what the engine adds behind it.
     *
     * It was the padding alone, with a comment arguing that the padding is the
     * whole of what the contract asks. It is not: the contract asks when the
     * frame about to be written will be heard, and the engine's own path sits
     * between the shared buffer and the speaker. `GetStreamLatency` reports
     * that path, has been bound at slot 5 since this backend was written, and
     * was never called.
     */
    override fun latencyNanos(): Long = synchronized(interfaceLock) {
        val audioClient = client
        val format = openFormat ?: return 0L
        if (audioClient.address() == 0L) return 0L
        return Arena.ofConfined().use { call ->
            val padding = readPadding(call, audioClient)
            format.nanosFor(padding.toLong()) + engineLatencyNanos(call, audioClient)
        }
    }

    /**
     * The engine's buffer less what it still holds, which is the room the write
     * loop waits for when there is none.
     */
    override fun writableFrames(): Long = synchronized(interfaceLock) {
        val audioClient = client
        if (openFormat == null || audioClient.address() == 0L) return 0L
        // Answered rather than thrown. readPadding raises when the endpoint has
        // gone, and the interface lists open and write as the two calls that
        // throw: a consumer polling this in its own loop would meet an
        // exception where the other four backends hand it a zero and let it
        // come back. The device going is what the next write reports.
        return runCatching {
            Arena.ofConfined().use { call ->
                (bufferFrames - readPadding(call, audioClient)).coerceAtLeast(0).toLong()
            }
        }.getOrDefault(0L)
    }

    /**
     * The engine's own share, or zero where it would not say.
     *
     * A REFERENCE_TIME, so hundreds of nanoseconds rather than the microseconds
     * it resembles. Zero on a refusal rather than a throw: a consumer asking
     * how far ahead it is has nothing to do with a failure here, and the
     * padding on its own is still the larger half of the answer.
     */
    private fun engineLatencyNanos(call: Arena, audioClient: MemorySegment): Long {
        val out = call.allocate(ValueLayout.JAVA_LONG)
        val getLatency = streamLatencyCall ?: com.method(audioClient, WasapiAbi.CLIENT_GET_STREAM_LATENCY, HR_OUT)
        val result = getLatency.invokeExact(audioClient, out) as Int
        if (result != WasapiAbi.S_OK) return 0L
        return out.get(ValueLayout.JAVA_LONG, 0) * WasapiAbi.NANOS_PER_REFTIME
    }

    /**
     * Always zero, which [Capability.UNDERRUN_COUNT] is absent to say.
     *
     * WASAPI keeps no underrun counter. The padding says what is queued at the
     * instant it is read, and a client that only looks when it writes cannot
     * tell a device that ran dry between two writes from one that did not.
     * Counting from that would produce a number shaped like a measurement and
     * filled with a guess.
     */
    override fun underrunCount(): Long = 0L

    override fun setVolume(volume: Float) {
        val wanted = volume.coerceIn(0f, 1f)
        if (group != null) {
            synchronized(group) { group.set(wanted) }
        } else {
            volumeValue = wanted
            applyOwnVolume()
        }
    }

    /**
     * Asked of the session for a group, since the slider is somebody else's to
     * move as well.
     */
    override fun volume(): Float {
        if (group == null) return volumeValue ?: 1f
        hearSlider()
        return group.volume ?: 1f
    }

    override fun onVolumeChanged(handler: (Float) -> Unit): () -> Unit = volumeHandlers.addVolume(handler)

    /**
     * The mute of the group's slider, or the stream's own volume at nothing for
     * a sink in no group, since the only mute Windows has is the row's.
     */
    override fun setMuted(muted: Boolean) {
        if (group != null) {
            synchronized(group) { group.setMuted(muted) }
        } else {
            mutedValue = muted
            applyOwnVolume()
        }
    }

    /** Asked of the session for a group, for the reason [volume] is. */
    override fun isMuted(): Boolean {
        if (group == null) return mutedValue ?: false
        hearSlider()
        return group.muted ?: false
    }

    override fun onMutedChanged(handler: (Boolean) -> Unit): () -> Unit = volumeHandlers.addMute(handler)

    /** Under the group's monitor, which is taken before [interfaceLock] and never after it. */
    override fun play(volume: Float) = applyVolume()

    override fun mute(muted: Boolean) = applyMute()

    /**
     * Nothing to do in the same session: the slider is this sink's as well, and
     * writing the volume back would pull the slider out of the person's hand.
     */
    override fun follow(volume: Float, leader: GroupVolume.Member) {
        if (!sharesSessionWith(leader)) play(volume)
    }

    override fun followMute(muted: Boolean, leader: GroupVolume.Member) {
        if (!sharesSessionWith(leader)) mute(muted)
    }

    private fun sharesSessionWith(other: GroupVolume.Member): Boolean =
        session != null && (other as? WasapiSink)?.session == session

    override fun moved(volume: Float) = volumeHandlers.tellVolume(volume)

    override fun muteChanged(muted: Boolean) = volumeHandlers.tellMute(muted)

    /**
     * Takes the group's slider and its mute where somebody else has put them.
     *
     * The session is read under the group's monitor, so what is heard is never
     * a volume of ours that is still on its way.
     */
    private fun hearSlider() {
        if (group == null) return
        ignoringFailure {
            com.ensureComOnThisThread()
            synchronized(group) {
                val heard = sessionVolume()
                val muted = sessionMute()
                if (heard != null && abs(heard - (group.volume ?: 1f)) >= VOLUME_STEP) group.moved(heard, this)
                if (muted != null) group.foundMuted(muted, this)
            }
        }
    }

    /** The group's monitor first and [interfaceLock] inside it, the order every path here takes them in. */
    private fun publishing(body: () -> Unit) {
        if (group == null) synchronized(interfaceLock) { body() } else synchronized(group) { synchronized(interfaceLock) { body() } }
    }

    /**
     * Brings a stream that has just opened to its own volume, or it and its
     * group to one. Under both locks.
     *
     * Another sink of the group playing in the session has the slider a person
     * may have just moved, so there the session is asked. Otherwise it is new,
     * or left over from a stream that has closed, and is told.
     */
    private fun arriveAtVolume() {
        if (group == null) return arriveAtOwnVolume()
        group.join(this)
        if (group.others(this).any(::sharesSessionWith)) return hearSlider()
        applyVolume()
        applyMute()
    }

    /**
     * Asked for at every open, whether or not anybody has set a volume, because
     * an interface that was handed out can still refuse the call. The samples
     * carry the volume from there, and the capability goes as it does where
     * there is no interface at all. Caller holds [interfaceLock].
     */
    private fun arriveAtOwnVolume() {
        if (streamVolume.address() == 0L || applyOwnVolume()) return
        com.release(streamVolume)
        streamVolume = MemorySegment.NULL
        openCapabilities = Capabilities(openCapabilities.supported - Capability.STREAM_VOLUME)
    }

    /** What the session is at, or null where there is none to ask. */
    private fun sessionVolume(): Float? = synchronized(interfaceLock) {
        val volume = simpleVolume
        if (volume.address() == 0L) return null
        Arena.ofConfined().use { call ->
            val out = call.allocate(ValueLayout.JAVA_FLOAT)
            val result = com.method(volume, WasapiAbi.VOLUME_GET_MASTER, WasapiShapes.OUT)
                .invokeExact(volume, out) as Int
            if (result == WasapiAbi.S_OK) out.get(ValueLayout.JAVA_FLOAT, 0).coerceIn(0f, 1f) else null
        }
    }

    /** Whether the session is muted, or null where there is none to ask. */
    private fun sessionMute(): Boolean? = synchronized(interfaceLock) {
        val volume = simpleVolume
        if (volume.address() == 0L) return null
        Arena.ofConfined().use { call ->
            val out = call.allocate(ValueLayout.JAVA_INT)
            val result = com.method(volume, WasapiAbi.VOLUME_GET_MUTE, WasapiShapes.OUT)
                .invokeExact(volume, out) as Int
            if (result == WasapiAbi.S_OK) out.get(ValueLayout.JAVA_INT, 0) != 0 else null
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // The last moment there is a session to ask, for the group's next sink.
        hearSlider()
        ignoringFailure {
            com.ensureComOnThisThread()
            synchronized(interfaceLock) {
                if (running && client.address() != 0L) callClient(WasapiAbi.CLIENT_STOP)
            }
        }
        running = false
        releaseInterfaces()
        ownStream.end()
        volumeHandlers.clear()
        openFormat = null
    }

    // -- open, step by step --------------------------------------------------

    private fun activateDevice(call: Arena): MemorySegment {
        val requested = config.device
        val out = call.allocate(ValueLayout.ADDRESS)
        val result = if (requested == null) {
            com.method(
                enumerator, WasapiAbi.GET_DEFAULT_AUDIO_ENDPOINT,
                WasapiShapes.TWO_INTS_OUT,
            ).invokeExact(enumerator, WasapiAbi.E_RENDER, WasapiAbi.E_CONSOLE, out) as Int
        } else {
            com.method(
                enumerator, WasapiAbi.GET_DEVICE,
                WasapiShapes.IN_OUT,
            ).invokeExact(enumerator, WasapiCom.wide(call, requested.value), out) as Int
        }
        hr(result, "IMMDeviceEnumerator::GetDevice")
        return out.get(ValueLayout.ADDRESS, 0)
    }

    private fun activateClient(call: Arena, target: MemorySegment): MemorySegment {
        val out = call.allocate(ValueLayout.ADDRESS)
        val result = com.method(
            target, WasapiAbi.DEVICE_ACTIVATE,
            WasapiShapes.ACTIVATE,
        ).invokeExact(
            target, WasapiCom.guid(call, WasapiAbi.IID_AUDIO_CLIENT),
            WasapiAbi.CLSCTX_ALL, MemorySegment.NULL, out,
        ) as Int
        hr(result, "IMMDevice::Activate(IAudioClient)")
        return out.get(ValueLayout.ADDRESS, 0)
    }

    /**
     * The stream format, always as a `WAVEFORMATEXTENSIBLE`.
     *
     * Always, rather than only past stereo, and the reason is what the plain
     * form cannot carry. `wFormatTag` says PCM or nothing, so a float stream
     * has no tag. `wBitsPerSample` is the container, so a 24-bit stream in a
     * 32-bit sample has nowhere to say which. And there is no field at all for
     * what each channel is. The tail below answers all three, and writing one
     * shape rather than two means there is one path to be wrong about.
     */
    private fun writeStreamFormat(call: Arena, format: AudioFormat): MemorySegment {
        val wfx = call.allocate(WasapiAbi.WFXE_SIZE, 8)
        val blockAlign = format.bytesPerFrame
        val containerBits = format.encoding.bytesPerSample * 8
        wfx.set(ValueLayout.JAVA_SHORT, WasapiAbi.WFX_FORMAT_TAG, WasapiAbi.WAVE_FORMAT_EXTENSIBLE.toShort())
        wfx.set(ValueLayout.JAVA_SHORT, WasapiAbi.WFX_CHANNELS, format.channels.toShort())
        wfx.set(ValueLayout.JAVA_INT, WasapiAbi.WFX_SAMPLES_PER_SEC, format.sampleRate)
        wfx.set(ValueLayout.JAVA_INT, WasapiAbi.WFX_AVG_BYTES_PER_SEC, format.sampleRate * blockAlign)
        wfx.set(ValueLayout.JAVA_SHORT, WasapiAbi.WFX_BLOCK_ALIGN, blockAlign.toShort())
        wfx.set(ValueLayout.JAVA_SHORT, WasapiAbi.WFX_BITS_PER_SAMPLE, containerBits.toShort())
        // Everything past the WAVEFORMATEX head, which is what the extensible
        // form adds and what a client declaring the plain one leaves out.
        wfx.set(
            ValueLayout.JAVA_SHORT, WasapiAbi.WFX_CB_SIZE,
            (WasapiAbi.WFXE_SIZE - WasapiAbi.WFX_SIZE).toShort(),
        )
        // How many of the container's bits carry signal. For an integer format
        // this is where 24-bit content in a 32-bit sample stops being a guess;
        // for a float one the container is the answer.
        wfx.set(
            ValueLayout.JAVA_SHORT, WasapiAbi.WFXE_SAMPLES,
            significantBitsOf(format).toShort(),
        )
        // Zero where the layout names nothing, which is what a mask of zero
        // means: the mapping is unspecified and the engine uses its own.
        wfx.set(
            ValueLayout.JAVA_INT, WasapiAbi.WFXE_CHANNEL_MASK,
            WasapiAbi.channelMaskOf(format.layout) ?: 0,
        )
        val subFormat = when (format.encoding) {
            PcmEncoding.F32LE, PcmEncoding.F64LE -> WasapiAbi.KSDATAFORMAT_SUBTYPE_IEEE_FLOAT
            PcmEncoding.U8, PcmEncoding.S16LE, PcmEncoding.S32LE -> WasapiAbi.KSDATAFORMAT_SUBTYPE_PCM
        }
        MemorySegment.copy(WasapiCom.guid(call, subFormat), 0L, wfx, WasapiAbi.WFXE_SUB_FORMAT, GUID_BYTES)
        return wfx
    }

    /**
     * How many bits the engine should read, clamped to what the container holds.
     *
     * `wValidBitsPerSample` has to be at most `wBitsPerSample` or the format is
     * malformed, and [AudioFormat] already refuses the other direction, so this
     * is a floor rather than a correction.
     */
    private fun significantBitsOf(format: AudioFormat): Int =
        format.significantBits.coerceIn(1, format.encoding.bytesPerSample * 8)

    private fun initialiseClient(call: Arena, audioClient: MemorySegment, format: AudioFormat) {
        val wfx = writeStreamFormat(call, format)

        // The profile is not honoured here, and Capability.LOW_LATENCY is
        // absent to say so. Windows has its own path to a short buffer,
        // IAudioClient3 with the engine period it reports, and that is
        // experimental-tier work that follows the Linux one rather than being
        // guessed at alongside it.
        val bufferNanos = config.effectiveBufferNanos ?: DEFAULT_BUFFER_NANOS
        val duration = bufferNanos / WasapiAbi.NANOS_PER_REFTIME

        val flags = WasapiAbi.STREAMFLAGS_AUTOCONVERTPCM or
            WasapiAbi.STREAMFLAGS_SRC_DEFAULT_QUALITY or
            WasapiAbi.STREAMFLAGS_NOPERSIST
        val result = com.method(
            audioClient, WasapiAbi.CLIENT_INITIALIZE,
            WasapiShapes.CLIENT_INITIALIZE,
        ).invokeExact(
            audioClient, WasapiAbi.SHAREMODE_SHARED, flags,
            duration, 0L, wfx, sessionId?.let { WasapiCom.guid(call, it) } ?: MemorySegment.NULL,
        ) as Int
        if (result == WasapiAbi.AUDCLNT_E_UNSUPPORTED_FORMAT) {
            throw AudioException("the audio engine refused $format even with AUTOCONVERTPCM")
        }
        hr(result, "IAudioClient::Initialize")
    }

    private class ServicePointers(
        val render: MemorySegment,
        val clock: MemorySegment,
        val volume: MemorySegment?,
        val session: MemorySegment?,
    )

    private fun service(call: Arena, audioClient: MemorySegment, iid: String, what: String): MemorySegment =
        serviceOrNull(call, audioClient, iid) ?: throw AudioException("IAudioClient::GetService($what) failed")

    private fun serviceOrNull(call: Arena, audioClient: MemorySegment, iid: String): MemorySegment? {
        val out = call.allocate(ValueLayout.ADDRESS)
        val result = com.method(
            audioClient, WasapiAbi.CLIENT_GET_SERVICE,
            WasapiShapes.IN_OUT,
        ).invokeExact(audioClient, WasapiCom.guid(call, iid), out) as Int
        if (result != WasapiAbi.S_OK) return null
        val pointer = out.get(ValueLayout.ADDRESS, 0)
        return if (pointer.address() == 0L) null else pointer
    }

    /**
     * The application's name and icon on the session, and deliberately not what
     * it is playing.
     *
     * [dev.hivens.libsound.SinkConfig.mediaName] is dropped here rather than
     * sent. The display name is what sndvol shows, Windows groups that panel by
     * application, and what is playing belongs to the transport controls
     * `libsound-session` publishes. A title in this field would say it a second
     * time, in the place the platform reserved for the other one.
     *
     * The name of a volume group does go in. The panel has a row for each
     * session, and rows of one application with one name would leave a person
     * guessing which slider is the music.
     */
    private fun nameTheSession(call: Arena) {
        val session = sessionControl
        if (session.address() == 0L) return
        val name = listOfNotNull(config.applicationName, config.volumeGroup?.name).joinToString(": ")
        runCatching {
            com.method(
                session, WasapiAbi.SESSION_CONTROL_SET_DISPLAY_NAME,
                WasapiShapes.IN_OUT,
            ).invokeExact(session, WasapiCom.wide(call, name), MemorySegment.NULL) as Int
        }.onFailure { log.debug("SetDisplayName failed: {}", it.message) }
        val icon = config.iconName ?: return
        runCatching {
            com.method(
                session, WasapiAbi.SESSION_CONTROL_SET_ICON_PATH,
                WasapiShapes.IN_OUT,
            ).invokeExact(session, WasapiCom.wide(call, icon), MemorySegment.NULL) as Int
        }.onFailure { log.debug("SetIconPath failed: {}", it.message) }
    }

    // -- small reads ---------------------------------------------------------

    private fun readBufferSize(call: Arena, audioClient: MemorySegment): Int {
        val out = call.allocate(ValueLayout.JAVA_INT)
        hr(
            com.method(
                audioClient, WasapiAbi.CLIENT_GET_BUFFER_SIZE,
                WasapiShapes.OUT,
            ).invokeExact(audioClient, out) as Int,
            "IAudioClient::GetBufferSize",
        )
        return out.get(ValueLayout.JAVA_INT, 0)
    }

    private fun readPadding(call: Arena, audioClient: MemorySegment): Int {
        val out = call.allocate(ValueLayout.JAVA_INT)
        val getPadding = paddingCall ?: com.method(audioClient, WasapiAbi.CLIENT_GET_CURRENT_PADDING, HR_OUT)
        val result = getPadding.invokeExact(audioClient, out) as Int
        if (result == WasapiAbi.AUDCLNT_E_DEVICE_INVALIDATED) {
            throw AudioException("the audio device went away mid-stream")
        }
        hr(result, "IAudioClient::GetCurrentPadding")
        return out.get(ValueLayout.JAVA_INT, 0)
    }

    private fun readClockFrequency(call: Arena, audioClock: MemorySegment): Long {
        val out = call.allocate(ValueLayout.JAVA_LONG)
        hr(
            com.method(
                audioClock, WasapiAbi.CLOCK_GET_FREQUENCY,
                WasapiShapes.OUT,
            ).invokeExact(audioClock, out) as Int,
            "IAudioClock::GetFrequency",
        )
        return out.get(ValueLayout.JAVA_LONG, 0)
    }

    private fun getBuffer(call: Arena, renderClient: MemorySegment, frames: Int): MemorySegment {
        val out = call.allocate(ValueLayout.ADDRESS)
        val get = getBufferCall ?: com.method(renderClient, WasapiAbi.RENDER_GET_BUFFER, GET_BUFFER)
        val result = get.invokeExact(renderClient, frames, out) as Int
        if (result == WasapiAbi.AUDCLNT_E_DEVICE_INVALIDATED) {
            throw AudioException("the audio device went away mid-stream")
        }
        hr(result, "IAudioRenderClient::GetBuffer")
        return out.get(ValueLayout.ADDRESS, 0)
    }

    private fun releaseBuffer(renderClient: MemorySegment, frames: Int) {
        // Every GetBuffer owes a ReleaseBuffer, and skipping one on an error path
        // wedges the engine on this stream until the client is destroyed.
        val release = releaseBufferCall ?: com.method(renderClient, WasapiAbi.RENDER_RELEASE_BUFFER, RELEASE_BUFFER)
        hr(release.invokeExact(renderClient, frames, 0) as Int, "IAudioRenderClient::ReleaseBuffer")
    }

    private fun callClient(slot: Int): Int {
        val audioClient = client
        if (audioClient.address() == 0L) return WasapiAbi.S_OK
        return com.method(
            audioClient, slot,
            WasapiShapes.SELF,
        ).invokeExact(audioClient) as Int
    }

    /**
     * A group nobody has set a volume for is left where it is, since its session
     * may be there already with a slider a person has moved.
     */
    private fun applyVolume(): Unit = synchronized(interfaceLock) {
        val volume = simpleVolume
        if (volume.address() == 0L) return
        val wanted = group?.volume ?: return
        runCatching {
            com.method(
                volume, WasapiAbi.VOLUME_SET_MASTER,
                WasapiShapes.FLOAT_CONTEXT,
            ).invokeExact(volume, wanted, sessionEvents.context) as Int
        }.onFailure { log.debug("SetMasterVolume failed: {}", it.message) }
    }

    /**
     * Apart from the volume, so that setting either never takes back what a
     * person has just done to the other.
     */
    private fun applyMute(): Unit = synchronized(interfaceLock) {
        val volume = simpleVolume
        if (volume.address() == 0L) return
        val wanted = group?.muted ?: return
        runCatching {
            com.method(volume, WasapiAbi.VOLUME_SET_MUTE, WasapiShapes.INT_OUT)
                .invokeExact(volume, if (wanted) 1 else 0, sessionEvents.context) as Int
        }.onFailure { log.debug("SetMute failed: {}", it.message) }
    }

    /** What a sink in no group is to play at, or null where nobody has said anything. */
    private fun ownVolume(): Float? = when (mutedValue) {
        true -> 0f
        false -> volumeValue ?: 1f
        null -> volumeValue
    }

    /** Whether the system took it. False as well where there is no interface to tell. */
    private fun applyOwnVolume(): Boolean = synchronized(interfaceLock) {
        val volume = streamVolume
        if (volume.address() == 0L) return false
        val wanted = ownVolume() ?: 1f
        runCatching {
            Arena.ofConfined().use { call ->
                val channels = channelCount(call, volume)
                val levels = call.allocateFrom(ValueLayout.JAVA_FLOAT, *FloatArray(channels) { wanted })
                hr(
                    com.method(volume, WasapiAbi.STREAM_VOLUME_SET_ALL, WasapiShapes.INT_OUT)
                        .invokeExact(volume, channels, levels) as Int,
                    "IAudioStreamVolume::SetAllVolumes",
                )
            }
        }.onFailure { log.debug("the stream keeps the volume it had: {}", it.message) }.isSuccess
    }

    /**
     * What the system plays each channel of this stream alone at, or null where
     * there is nobody to ask. [volume] answers with what was set and cannot tell
     * whether it arrived.
     */
    fun channelVolumes(): List<Float>? = synchronized(interfaceLock) {
        val volume = streamVolume
        if (volume.address() == 0L) return null
        Arena.ofConfined().use { call ->
            val channels = channelCount(call, volume)
            val levels = call.allocate(ValueLayout.JAVA_FLOAT, channels.toLong())
            hr(
                com.method(volume, WasapiAbi.STREAM_VOLUME_GET_ALL, WasapiShapes.INT_OUT)
                    .invokeExact(volume, channels, levels) as Int,
                "IAudioStreamVolume::GetAllVolumes",
            )
            levels.toArray(ValueLayout.JAVA_FLOAT).toList()
        }
    }

    /** Asked of the stream, since both calls above are refused for any other number. */
    private fun channelCount(call: Arena, volume: MemorySegment): Int {
        val out = call.allocate(ValueLayout.JAVA_INT)
        hr(
            com.method(volume, WasapiAbi.STREAM_VOLUME_GET_CHANNEL_COUNT, WasapiShapes.OUT)
                .invokeExact(volume, out) as Int,
            "IAudioStreamVolume::GetChannelCount",
        )
        return out.get(ValueLayout.JAVA_INT, 0)
    }

    private fun releaseInterfaces() {
        synchronized(interfaceLock) {
            group?.leave(this)
            session = null
            hearing?.let(sessionEvents::unregister)
            hearing = null
            val held = listOf(sessionControl, simpleVolume, streamVolume, clock, render, client, device)
            // The bound calls go with the pointers they were bound to: kept, the
            // next open would call through the interfaces released below.
            paddingCall = null
            getBufferCall = null
            releaseBufferCall = null
            positionCall = null
            streamLatencyCall = null
            sessionControl = MemorySegment.NULL
            simpleVolume = MemorySegment.NULL
            streamVolume = MemorySegment.NULL
            clock = MemorySegment.NULL
            render = MemorySegment.NULL
            client = MemorySegment.NULL
            device = MemorySegment.NULL
            // Released inside the lock rather than after it. Nulling the fields
            // stops the next caller from finding a pointer. It does nothing for
            // the caller already holding one, and that is the caller a release
            // outside the lock would pull the object out from under.
            //
            // Reverse order of acquisition: the services come from the client,
            // so they go first.
            held.forEach { com.release(it) }
        }
    }

    private fun hr(result: Int, what: String) {
        if (result < 0) throw AudioException("$what failed: 0x${Integer.toHexString(result)}")
    }

    /** A quarter of the buffer, bounded: short enough to refill, long enough not to spin. */
    private fun pollIntervalMillis(format: AudioFormat): Long =
        (format.nanosFor(bufferFrames.toLong()) / 4_000_000L).coerceIn(1L, 20L)

    private companion object {
        const val DEFAULT_BUFFER_NANOS = 200_000_000L

        /** Two volumes closer than this are one, which is finer than the mixer's own step. */
        const val VOLUME_STEP = 0.0005f

        /** `HRESULT f(this, out)`: GetCurrentPadding, GetStreamLatency. */
        val HR_OUT: FunctionDescriptor =
            WasapiShapes.OUT

        /** `IAudioRenderClient::GetBuffer(this, frames, out)`. */
        val GET_BUFFER: FunctionDescriptor =
            WasapiShapes.INT_OUT

        /** `IAudioRenderClient::ReleaseBuffer(this, frames, flags)`. */
        val RELEASE_BUFFER: FunctionDescriptor =
            WasapiShapes.TWO_INTS

        /** `IAudioClock::GetPosition(this, position, qpc)`. */
        val GET_POSITION: FunctionDescriptor =
            WasapiShapes.IN_OUT

        /** Below this every platform agrees, so there is nothing to place and nothing to refuse. */
        const val UNIVERSAL_CHANNELS = 2

        /**
         * What the engine takes, which is every encoding but the widest.
         *
         * A 64-bit float is refused outright, `AUTOCONVERTPCM` included: the
         * mix format is a 32-bit float and the flag's conversion does not reach
         * past it.
         */
        val ACCEPTED_ENCODINGS: Set<PcmEncoding> = PcmEncoding.entries.toSet() - PcmEncoding.F64LE

        /** `GUID` is sixteen bytes, and the SubFormat field is one. */
        const val GUID_BYTES = 16L
    }
}
