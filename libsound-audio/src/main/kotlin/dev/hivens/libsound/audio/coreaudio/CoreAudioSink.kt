package dev.hivens.libsound.audio.coreaudio

import dev.hivens.libsound.AudioException
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.PcmRingBuffer
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.audio.GroupVolume
import dev.hivens.libsound.audio.SampleVolume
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
 * An [AudioSink] over a CoreAudio output unit.
 *
 * CoreAudio pulls and the sink contract pushes, so a [PcmRingBuffer] sits
 * between them -- the shape the problem already has rather than an adapter added
 * for symmetry. [write] parks until the render callback has taken the bytes,
 * which is the same pacing the other backends give and is what lets a producer's
 * write loop double as its clock.
 *
 * ## What macOS does not have
 *
 * No per-application volume in any public API. [setVolume] drives the output
 * unit's own gain, which is applied to our samples inside the unit: audible, and
 * invisible to everything in the OS. So this backend does not claim
 * `STREAM_VOLUME`, and a settings screen that asks first will not draw a slider
 * promising the system mixer will follow.
 *
 * ## The render callback runs on a real-time thread
 *
 * It takes the ring's lock and copies, and does nothing else -- no allocation
 * beyond what reinterpreting a native pointer costs, no logging, no native call.
 * A garbage collection pause can still land on it and be heard, which is true of
 * every JVM audio path including JavaSound's, and the honest mitigation is the
 * buffer depth below, not a claim that it cannot happen.
 */
internal class CoreAudioSink(
    private val lib: CoreAudioLibrary,
    private val config: SinkConfig,
    override val capabilities: Capabilities,
    /** The volume and the mute, which are the group's for a sink in one. */
    private val slider: GroupVolume,
    private val deviceIdOf: (String) -> Int?,
) : AudioSink, GroupVolume.Member {

    private val log = LoggerFactory.getLogger("libsound.CoreAudio")

    private val closed = AtomicBoolean(false)

    /**
     * Held across every use of the unit, not only across the swap.
     *
     * Guarding the swap alone leaves the ordinary race: a caller reads the
     * pointer into a local, close() disposes it, and the caller then makes a
     * native call on a disposed unit. Reading it under the lock and calling
     * under the same lock is what actually closes that, and the calls in
     * question are property sets rather than anything that blocks.
     */
    private val unitLock = Any()

    /** Run [body] on the unit if there is one, with dispose held off meanwhile. */
    private inline fun <T> withUnit(absent: T, body: (MemorySegment) -> T): T = synchronized(unitLock) {
        val current = unit
        if (current.address() == 0L) absent else body(current)
    }

    @Volatile
    private var unit: MemorySegment = MemorySegment.NULL

    @Volatile
    private var openFormat: AudioFormat? = null

    @Volatile
    private var running = false

    /**
     * Frames of real audio the callback has handed to the device.
     *
     * Counted rather than read off a clock: `AudioTimeStamp.mSampleTime` is the
     * device's continuous sample time, which keeps advancing through an underrun
     * on samples this stream never provided. The same trap libpulse's
     * `pa_stream_get_time` sets, and the same answer -- count what was actually
     * consumed, so a starved stream stalls a consumer's clock instead of running
     * it away.
     */
    private val framesRendered = AtomicLong(0)

    /**
     * Periods the callback could not fill from the ring.
     *
     * Counted where it happens rather than derived from the ring's byte
     * counters, because what a consumer backing off a latency profile watches
     * is how often the device went hungry, not how many bytes of silence that
     * came to.
     */
    private val underruns = AtomicLong(0)

    /**
     * Whether anybody has started feeding this sink since [open].
     *
     * The contract says open starts the device, so the unit pulls from the
     * moment it returns and every render before the first write comes up short.
     * Counting those would make the number a consumer watches to decide whether
     * it asked for too short a buffer report a guaranteed burst at every open
     * and every track change, which is noise in the one place the count is
     * supposed to be signal.
     */
    @Volatile
    private var fed = false

    /** Read by the render callback, and replaced wholesale on each open. */
    @Volatile
    private var ring: PcmRingBuffer? = null

    /** Pre-allocated so the callback never allocates one. Sized at open. */
    @Volatile
    private var scratch: ByteArray = ByteArray(0)

    @Volatile
    private var frameBytes = 0

    /** What a render with nothing to hear is filled with, by the encoding of this open. */
    @Volatile
    private var silence: Byte = 0

    /**
     * Holds the upcall stub, and outlives every callback by construction: it is
     * closed only after the unit has been disposed, which is the point past
     * which no callback can still be in flight. Getting that order wrong is the
     * one mistake here that corrupts memory rather than merely failing.
     */
    private val stubArena: Arena = Arena.ofShared()

    private val renderStub: MemorySegment by lazy { CoreAudioShapes.RENDER_CALLBACK.stub(this, stubArena) }

    override val format: AudioFormat? get() = openFormat

    override val isOpen: Boolean get() = unit.address() != 0L && !closed.get()

    /**
     * All five, because an ASBD expresses all five and the unit converts
     * between linear PCM formats on its input scope.
     *
     * Not a list written here to be believed: the macOS row of CI runs the
     * contract suite against a real output unit, and the suite asserts this set
     * against what [open] actually takes. A platform that refuses one of them
     * is a red build there rather than a surprise for somebody with a Mac.
     */
    override val acceptedEncodings: Set<PcmEncoding> get() = PcmEncoding.entries.toSet()

    /**
     * The encoding, and nothing else.
     *
     * The layout is not consulted and [dev.hivens.libsound.Capability.CHANNEL_PLACEMENT] is absent:
     * placing channels here needs `kAudioUnitProperty_AudioChannelLayout` and
     * the `kAudioChannelLabel_*` values behind it, and those are ABI numbers
     * that have to come from `tools/coreaudio-oracle.c` before anything is
     * written against them. The oracle prints them and runs on the macOS row;
     * until a run has, this backend takes a count and says so.
     */
    override fun accepts(format: AudioFormat): Boolean = true

    override fun open(format: AudioFormat) {
        if (closed.get()) throw AudioException("sink is closed")
        // No refusal here on purpose. Every encoding is expressible as an ASBD,
        // and whether this unit takes one is the unit's answer rather than
        // ours: AudioUnitSetProperty refuses a format it cannot render, and
        // checkStatus turns that into the AudioException a consumer walking a
        // ladder is already catching.
        // Not open from here until the last line of this method says otherwise.
        // Everything below can fail, and a consumer walking down a ladder of
        // encodings reads isOpen and format between the rungs: left standing,
        // the previous format would describe a unit that has been disposed, and
        // writableFrames would offer room in a ring nothing drains.
        openFormat = null
        disposeUnit()
        // The old ring goes with the old unit. Nothing drains it any more, so a
        // producer parked on it would stay parked through a reopen that looked
        // to everyone else like a fresh start.
        ring?.close()

        frameBytes = format.bytesPerFrame
        silence = SampleVolume.silenceOf(format.encoding)
        // The profile is not honoured here either, and for the reason the
        // constant already gives: the ring depth that survives a garbage
        // collection on this platform has not been measured, and no runner this
        // library has can measure it. Capability.LOW_LATENCY is absent.
        val depthFrames = format.framesFor(config.effectiveBufferNanos ?: DEFAULT_BUFFER_NANOS)
            .coerceAtLeast(MAX_FRAMES_PER_SLICE.toLong())
        ring = PcmRingBuffer((depthFrames * frameBytes).toInt(), frameBytes)
        scratch = ByteArray(MAX_FRAMES_PER_SLICE * frameBytes)
        framesRendered.set(0)
        underruns.set(0)
        fed = false

        // 'ahal' only where a device was named: 'def ' follows the system
        // default and keeps following it when the default moves, which is what
        // a null device in the config asks for.
        val pinned = config.device?.let { deviceIdOf(it.value) }
        if (config.device != null && pinned == null) {
            throw AudioException("no such output device: ${config.device?.value}")
        }

        val fresh = Arena.ofConfined().use { setup ->
            val description = setup.allocate(CoreAudioAbi.COMPONENT_SIZE, 4)
            description.set(ValueLayout.JAVA_INT, CoreAudioAbi.COMPONENT_TYPE, CoreAudioAbi.UNIT_TYPE_OUTPUT)
            description.set(
                ValueLayout.JAVA_INT, CoreAudioAbi.COMPONENT_SUBTYPE,
                if (pinned != null) CoreAudioAbi.UNIT_SUBTYPE_HAL_OUTPUT else CoreAudioAbi.UNIT_SUBTYPE_DEFAULT_OUTPUT,
            )
            description.set(
                ValueLayout.JAVA_INT, CoreAudioAbi.COMPONENT_MANUFACTURER,
                CoreAudioAbi.UNIT_MANUFACTURER_APPLE,
            )
            description.set(ValueLayout.JAVA_INT, CoreAudioAbi.COMPONENT_FLAGS, 0)
            description.set(ValueLayout.JAVA_INT, CoreAudioAbi.COMPONENT_FLAGS_MASK, 0)

            val component = lib.handle("AudioComponentFindNext")
                .invokeExact(MemorySegment.NULL, description) as MemorySegment
            if (component.address() == 0L) throw AudioException("no output audio unit on this system")

            val out = setup.allocate(ValueLayout.ADDRESS)
            checkStatus("AudioComponentInstanceNew", lib.handle("AudioComponentInstanceNew").invokeExact(component, out) as Int)
            out.get(ValueLayout.ADDRESS, 0)
        }
        if (fresh.address() == 0L) throw AudioException("AudioComponentInstanceNew returned null")

        try {
            Arena.ofConfined().use { setup ->
                if (pinned != null) {
                    val id = setup.allocate(ValueLayout.JAVA_INT)
                    id.set(ValueLayout.JAVA_INT, 0, pinned)
                    checkStatus(
                        "set CurrentDevice",
                        lib.handle("AudioUnitSetProperty").invokeExact(
                            fresh, CoreAudioAbi.OUTPUT_UNIT_PROPERTY_CURRENT_DEVICE,
                            CoreAudioAbi.SCOPE_GLOBAL, CoreAudioAbi.ELEMENT_OUTPUT, id, 4,
                        ) as Int,
                    )
                }

                val asbd = setup.allocate(CoreAudioAbi.ASBD_SIZE, 8)
                writeStreamFormat(asbd, format)
                // The *input* scope of an output unit is what we feed, and its
                // output scope is the device. Setting the format on the wrong
                // one is accepted and then plays nothing.
                checkStatus(
                    "set StreamFormat",
                    lib.handle("AudioUnitSetProperty").invokeExact(
                        fresh, CoreAudioAbi.UNIT_PROPERTY_STREAM_FORMAT,
                        CoreAudioAbi.SCOPE_INPUT, CoreAudioAbi.ELEMENT_OUTPUT,
                        asbd, CoreAudioAbi.ASBD_SIZE.toInt(),
                    ) as Int,
                )

                // Pinned rather than left to the unit, because the scratch the
                // callback copies through is sized against it and a slice larger
                // than the scratch would be a truncated period.
                val slice = setup.allocate(ValueLayout.JAVA_INT)
                slice.set(ValueLayout.JAVA_INT, 0, MAX_FRAMES_PER_SLICE)
                checkStatus(
                    "set MaximumFramesPerSlice",
                    lib.handle("AudioUnitSetProperty").invokeExact(
                        fresh, CoreAudioAbi.UNIT_PROPERTY_MAXIMUM_FRAMES_PER_SLICE,
                        CoreAudioAbi.SCOPE_GLOBAL, CoreAudioAbi.ELEMENT_OUTPUT, slice, 4,
                    ) as Int,
                )

                val callback = setup.allocate(CoreAudioAbi.RENDER_CALLBACK_SIZE, 8)
                callback.set(ValueLayout.ADDRESS, CoreAudioAbi.RENDER_CALLBACK_PROC, renderStub)
                callback.set(ValueLayout.ADDRESS, CoreAudioAbi.RENDER_CALLBACK_REFCON, MemorySegment.NULL)
                checkStatus(
                    "set RenderCallback",
                    lib.handle("AudioUnitSetProperty").invokeExact(
                        fresh, CoreAudioAbi.UNIT_PROPERTY_SET_RENDER_CALLBACK,
                        CoreAudioAbi.SCOPE_INPUT, CoreAudioAbi.ELEMENT_OUTPUT,
                        callback, CoreAudioAbi.RENDER_CALLBACK_SIZE.toInt(),
                    ) as Int,
                )
            }
            checkStatus("AudioUnitInitialize", lib.handle("AudioUnitInitialize").invokeExact(fresh) as Int)
        } catch (e: Throwable) {
            ignoringFailure { lib.handle("AudioComponentInstanceDispose").invokeExact(fresh) as Int }
            throw e
        }

        // Asked again under the lock a close takes. One that ran since the first
        // line found no unit to dispose of, and has freed the callback this one
        // would be started with.
        val late = synchronized(unitLock) {
            val ended = closed.get()
            if (!ended) {
                unit = fresh
                openFormat = format
                slider.join(this)
            }
            ended
        }
        if (late) {
            ignoringFailure { lib.handle("AudioComponentInstanceDispose").invokeExact(fresh) as Int }
            throw AudioException("sink is closed")
        }
        applyVolume()
        // The contract's first rule: open starts the device.
        start()
        log.debug("output unit open: {} ring={} frames", format, depthFrames)
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        val format = openFormat ?: throw AudioException("write before open")
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "range $offset..${offset + length} outside array of ${data.size}"
        }
        require(length % format.bytesPerFrame == 0) {
            "length ($length) must be a whole number of frames (${format.bytesPerFrame})"
        }
        val current = ring ?: throw AudioException("write on a closed sink")
        // From here the device running dry is the consumer falling behind
        // rather than the consumer not having started.
        fed = true
        if (!current.writeFully(data, offset, length)) {
            throw AudioException("sink closed while writing")
        }
    }

    override fun start() = withUnit(Unit) { current ->
        if (running) return@withUnit
        checkStatus("AudioOutputUnitStart", lib.handle("AudioOutputUnitStart").invokeExact(current) as Int)
        running = true
    }

    override fun stop() = withUnit(Unit) { current ->
        if (!running) return@withUnit
        checkStatus("AudioOutputUnitStop", lib.handle("AudioOutputUnitStop").invokeExact(current) as Int)
        running = false
    }

    override fun flush() {
        // Valid while stopped, and never credits what it drops: only bytes the
        // callback actually read are counted, and these were never read.
        ring?.clear()
    }

    override fun framePosition(): Long = framesRendered.get()

    /**
     * What is still queued here, and not the device's own delay behind it.
     *
     * Which makes it short of what the contract asks for, and
     * [dev.hivens.libsound.Capability.TOTAL_LATENCY] is absent to say so rather than the number
     * being quietly redefined. This used to carry an argument that a fill level
     * is the right answer because a fixed device delay does not move when a
     * flush empties the queue. That is true and beside the point: the question
     * is when the frame about to be written will be heard, and the fixed part
     * is part of the answer.
     *
     * Closing it needs `kAudioUnitProperty_Latency` and the device's own safety
     * offset, whose property values are ABI numbers like every other here and
     * have to come from `tools/coreaudio-oracle.c` on the macOS row before
     * anything is written against them.
     */
    override fun latencyNanos(): Long {
        val format = openFormat ?: return 0L
        val buffered = ring?.available() ?: return 0L
        return format.nanosFor((buffered / format.bytesPerFrame).toLong())
    }

    /**
     * What the ring has room for, which is where a write parks when it has none.
     *
     * The closed flag and the ring's own as well as the format, because close
     * closes the ring to free a parked producer and a closed ring still reports
     * its whole capacity as free.
     */
    override fun writableFrames(): Long {
        if (closed.get()) return 0L
        val format = openFormat ?: return 0L
        val current = ring ?: return 0L
        return if (current.isClosed()) 0L else (current.free() / format.bytesPerFrame).toLong()
    }

    /**
     * Renders where the unit asked for audio and the ring had less.
     *
     * One of the two gaps, and the one a callback can count. The other is a
     * render this client was late for, which increments nothing here because
     * nothing ran. The native PipeWire sink reports that half by asking the
     * graph, which keeps its own account of every cycle. CoreAudio publishes no
     * equivalent that this has found, so the half stays missing and is said to
     * be rather than left to be discovered.
     */
    override fun underrunCount(): Long = underruns.get()

    /** Under the slider's monitor, which is taken before [unitLock] and never after it. */
    override fun setVolume(volume: Float) = synchronized(slider) { slider.set(volume.coerceIn(0f, 1f)) }

    override fun volume(): Float = slider.volume ?: 1f

    /** The gain at nothing, since the unit has no mute of its own. */
    override fun setMuted(muted: Boolean) = synchronized(slider) { slider.setMuted(muted) }

    override fun isMuted(): Boolean = slider.muted ?: false

    override fun play(volume: Float) = applyVolume()

    override fun mute(muted: Boolean) = applyVolume()

    /** Never called, for want of a mixer somebody else could move it in. The same goes for [muteChanged]. */
    override fun moved(volume: Float) = Unit

    override fun muteChanged(muted: Boolean) = Unit

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Free a producer parked in write() first: the thread that could rescue
        // it is never the producer itself.
        ring?.close()
        disposeUnit()
        openFormat = null
        renderFailure?.let { log.warn("the render callback failed at least once: {}", it) }
        // Only here. The unit is disposed, so no render callback can be in
        // flight and nothing native still holds a pointer into this arena.
        ignoringFailure { stubArena.close() }
    }

    // -- the render callback, on a real-time thread ---------------------------

    // Public rather than internal although nothing outside calls it: Kotlin
    // mangles an internal function's name and findVirtual looks up what is
    // written, so the mangled lookup fails and the sink reports no audio unit on
    // a machine that has one.

    fun onRender(
        unusedRefCon: MemorySegment,
        actionFlags: MemorySegment,
        unusedTimeStamp: MemorySegment,
        unusedBus: Int,
        frames: Int,
        ioData: MemorySegment,
    ): Int {
        try {
            val buffers = ioData.reinterpret(CoreAudioAbi.BUFFER_LIST_BUFFERS)
                .get(ValueLayout.JAVA_INT, CoreAudioAbi.BUFFER_LIST_NUMBER_BUFFERS)
            if (buffers < 1) return CoreAudioAbi.NO_ERROR
            val list = ioData.reinterpret(
                CoreAudioAbi.BUFFER_LIST_BUFFERS + CoreAudioAbi.BUFFER_SIZE * buffers,
            )

            // The format asked for is interleaved, so one buffer is what comes
            // back. Anything else is a format we did not request, and silencing the
            // extras is the only response that is not noise.
            for (index in 1 until buffers) {
                fillWithSilence(list, index)
            }

            val buffer = list.asSlice(CoreAudioAbi.BUFFER_LIST_BUFFERS, CoreAudioAbi.BUFFER_SIZE)
            val capacity = buffer.get(ValueLayout.JAVA_INT, CoreAudioAbi.BUFFER_DATA_BYTE_SIZE)
            val data = buffer.get(ValueLayout.ADDRESS, CoreAudioAbi.BUFFER_DATA)
            if (data.address() == 0L || capacity <= 0) return CoreAudioAbi.NO_ERROR

            val bytesPerFrame = frameBytes
            val source = ring
            val wanted = minOf(capacity, frames * bytesPerFrame, scratch.size)
                .let { it - it % bytesPerFrame.coerceAtLeast(1) }
            if (source == null || bytesPerFrame <= 0 || wanted <= 0) {
                fillWithSilence(list, 0)
                markSilence(actionFlags)
                return CoreAudioAbi.NO_ERROR
            }

            val real = source.read(scratch, 0, wanted)
            // The ring makes up a shortfall with zeros, and in unsigned samples
            // a zero is as far from silence as they go.
            if (real < wanted) scratch.fill(silence, real, wanted)
            MemorySegment.copy(
                scratch, 0, data.reinterpret(capacity.toLong()), ValueLayout.JAVA_BYTE, 0L, wanted,
            )
            if (wanted < capacity) {
                data.reinterpret(capacity.toLong()).asSlice(wanted.toLong()).fill(silence)
            }
            if (real > 0) framesRendered.addAndGet((real / bytesPerFrame).toLong()) else markSilence(actionFlags)
            // A short read is the device asking for audio nobody had ready. One
            // atomic increment, which is what this may cost on a real-time
            // thread. Not counted before the first write, where a dry ring is
            // the ordinary state of a sink that has been opened and not yet fed.
            if (real < wanted && fed) underruns.incrementAndGet()
        } catch (e: Throwable) {
            // A throw crossing an upcall boundary is undefined. Nothing here is
            // worth risking that for, and a period of silence is survivable.
            ignoringFailure { fillWithSilence(ioData.reinterpret(CoreAudioAbi.BUFFER_LIST_BUFFERS + CoreAudioAbi.BUFFER_SIZE), 0) }
            renderFailure = e.message
        }
        return CoreAudioAbi.NO_ERROR
    }

    /**
     * Why the callback last went quiet, reported from [close] rather than from
     * the callback itself.
     *
     * Logging on a real-time thread allocates and may take a lock held by
     * whatever the logging backend is doing, which turns one bad period into
     * several. Recording a string and printing it where blocking is allowed
     * costs a volatile write and loses nothing.
     */
    @Volatile
    private var renderFailure: String? = null

    private fun fillWithSilence(list: MemorySegment, index: Int) {
        val buffer = list.asSlice(
            CoreAudioAbi.BUFFER_LIST_BUFFERS + CoreAudioAbi.BUFFER_SIZE * index,
            CoreAudioAbi.BUFFER_SIZE,
        )
        val size = buffer.get(ValueLayout.JAVA_INT, CoreAudioAbi.BUFFER_DATA_BYTE_SIZE)
        val data = buffer.get(ValueLayout.ADDRESS, CoreAudioAbi.BUFFER_DATA)
        if (data.address() != 0L && size > 0) data.reinterpret(size.toLong()).fill(silence)
    }

    private fun markSilence(actionFlags: MemorySegment) {
        if (actionFlags.address() == 0L) return
        val flags = actionFlags.reinterpret(4)
        flags.set(
            ValueLayout.JAVA_INT, 0,
            flags.get(ValueLayout.JAVA_INT, 0) or CoreAudioAbi.RENDER_ACTION_OUTPUT_IS_SILENCE,
        )
    }

    // -- internals ------------------------------------------------------------

    /**
     * The shape, as an ASBD.
     *
     * Every encoding is expressible here, and expressible is not the same as
     * accepted: the unit answers when the property is set, and a format it
     * will not take fails the open, which is the answer a consumer walks its
     * ladder down from.
     */
    private fun writeStreamFormat(asbd: MemorySegment, format: AudioFormat) {
        val bitsPerChannel = format.encoding.bytesPerSample * 8
        val flags = CoreAudioAbi.FORMAT_FLAGS_NATIVE_ENDIAN or CoreAudioAbi.FORMAT_FLAG_IS_PACKED or
            when (format.encoding) {
                PcmEncoding.F32LE, PcmEncoding.F64LE -> CoreAudioAbi.FORMAT_FLAG_IS_FLOAT
                PcmEncoding.S16LE, PcmEncoding.S32LE -> CoreAudioAbi.FORMAT_FLAG_IS_SIGNED_INTEGER
                // Unsigned integer is the absence of both flags rather than a
                // flag of its own, which is what linear PCM means by U8.
                PcmEncoding.U8 -> 0
            }
        asbd.set(ValueLayout.JAVA_DOUBLE, CoreAudioAbi.ASBD_SAMPLE_RATE, format.sampleRate.toDouble())
        asbd.set(ValueLayout.JAVA_INT, CoreAudioAbi.ASBD_FORMAT_ID, CoreAudioAbi.FORMAT_LINEAR_PCM)
        asbd.set(ValueLayout.JAVA_INT, CoreAudioAbi.ASBD_FORMAT_FLAGS, flags)
        asbd.set(ValueLayout.JAVA_INT, CoreAudioAbi.ASBD_BYTES_PER_PACKET, format.bytesPerFrame)
        asbd.set(ValueLayout.JAVA_INT, CoreAudioAbi.ASBD_FRAMES_PER_PACKET, 1)
        asbd.set(ValueLayout.JAVA_INT, CoreAudioAbi.ASBD_BYTES_PER_FRAME, format.bytesPerFrame)
        asbd.set(ValueLayout.JAVA_INT, CoreAudioAbi.ASBD_CHANNELS_PER_FRAME, format.channels)
        asbd.set(ValueLayout.JAVA_INT, CoreAudioAbi.ASBD_BITS_PER_CHANNEL, bitsPerChannel)
    }

    private fun applyVolume() = withUnit(Unit) { current ->
        val rc = lib.handle("AudioUnitSetParameter").invokeExact(
            current, CoreAudioAbi.HAL_PARAM_VOLUME,
            CoreAudioAbi.SCOPE_GLOBAL, CoreAudioAbi.ELEMENT_OUTPUT, if (isMuted()) 0f else volume(), 0,
        ) as Int
        // Best effort by contract: a unit that refuses its own gain parameter is
        // not a reason to fail a call the caller cannot do anything about.
        if (rc != CoreAudioAbi.NO_ERROR) log.debug("output unit refused volume: {}", rc)
    }

    private fun disposeUnit() {
        val current = synchronized(unitLock) {
            val held = unit
            unit = MemorySegment.NULL
            held
        }
        running = false
        slider.leave(this)
        if (current.address() == 0L) return
        runCatching {
            lib.handle("AudioOutputUnitStop").invokeExact(current) as Int
            lib.handle("AudioUnitUninitialize").invokeExact(current) as Int
            lib.handle("AudioComponentInstanceDispose").invokeExact(current) as Int
        }.onFailure { log.warn("output unit teardown threw: {}", it.message) }
    }

    private fun checkStatus(what: String, status: Int) {
        if (status != CoreAudioAbi.NO_ERROR) throw AudioException("$what failed: ${statusText(status)}")
    }

    private companion object {
        /**
         * 200 ms unless the caller says otherwise, matching the libpulse
         * backend. Lower is reachable here, but the depth that survives a
         * garbage collection has not been measured, and guessing it downwards
         * buys an underrun -- which stalls a clock exactly like the latency it
         * was meant to save.
         */
        const val DEFAULT_BUFFER_NANOS = 200_000_000L

        /**
         * Pinned on the unit, and the size of the scratch the callback copies
         * through. Generous: a period this long is far past anything a device
         * asks for, and the cost of the headroom is one array per open.
         */
        const val MAX_FRAMES_PER_SLICE = 4_096

        /**
         * OSStatus is often a four-character code, so the number alone says
         * nothing. Printing both is the difference between a log line that
         * identifies the failure and one that has to be looked up.
         */
        fun statusText(status: Int): String {
            val chars = CharArray(4) { index -> ((status shr (24 - index * 8)) and 0xFF).toChar() }
            val printable = chars.all { it.code in 32..126 }
            return if (printable) "$status ('${String(chars)}')" else status.toString()
        }
    }
}
