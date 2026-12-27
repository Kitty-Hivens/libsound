package dev.hivens.libsound

/**
 * A PCM output channel: open it, write to it, and read back where the device
 * actually is.
 *
 * ## Why the contract is this long
 *
 * The signatures are the easy half. Consumers that drive an audio/video clock
 * from [framePosition] depend on a set of behaviours that no signature states,
 * and a backend can satisfy every method here while breaking synchronisation
 * in ways that look like decoder bugs. skinema learned each of these the
 * expensive way against JavaSound, and they are written down so a second
 * backend does not have to.
 *
 * Every rule below is asserted by the contract suite that ships in this
 * module's test fixtures. A backend that passes it is a backend a clock can
 * ride on.
 *
 * ### open() starts the device
 *
 * Not "prepares" -- starts. A consumer that wants silence calls [stop]
 * immediately afterwards, and that is the sequence the pipeline is written
 * around. A backend that opens paused strands a consumer waiting for a
 * position that will never move.
 *
 * ### open() resets the position to zero
 *
 * A clock re-anchors by reading the fresh line at a known point and assumes it
 * counts from zero. A backend that continues an older count makes every
 * position after a reopen wrong by the length of everything played before it.
 *
 * ### write() blocks until the device has consumed the samples
 *
 * This is the pacing. There is no separate frame-rate loop on the consumer's
 * audio thread -- the write returning *is* the signal that time has passed. A
 * backend that buffers the whole write and returns immediately turns the
 * consumer's decode loop into a busy loop and makes a stall watchdog fire
 * during healthy playback. Where a ring buffer sits in the path, the blocking
 * point is "the ring has drained enough", never "the ring accepted the bytes".
 *
 * ### stop() freezes the position, start() resumes it
 *
 * A seek freezes the device first and only then reads the playhead. Reading
 * first would sample a position that the still-draining buffer is about to
 * move past, and re-anchoring a mastered clock backward is the one transition
 * a video pacer cannot absorb.
 *
 * ### flush() discards what has not been played
 *
 * Safe to call while stopped, which is where a seek calls it.
 *
 * ### framePosition() answers while a write is in flight
 *
 * A consumer's clock reads the playhead from a thread that is not the one
 * writing, and it reads it often. So a read must not wait for the write in
 * flight to finish. What it may wait for is one transfer to the device, which
 * is a buffer round trip at worst. What it may never wait for is the length of
 * the write, which at [LatencyProfile.RELAXED] is a fifth of a second and
 * against a stopped device is forever.
 *
 * The same goes for [latencyNanos]. Every backend here satisfies this by
 * construction rather than by care, because each one's long wait releases
 * whatever it holds: `pa_threaded_mainloop_wait` gives up the mainloop lock,
 * the WASAPI sink sleeps outside its interface lock, the CoreAudio ring parks
 * on a condition, and JavaSound blocks inside the JDK holding nothing of ours.
 * It is written down because a fifth backend would not get it for free, and
 * because a consumer that could not rely on it would have to poll the playhead
 * from the writing thread, which is the one thread that cannot.
 *
 * ### framePosition() need not be monotonic across a flush
 *
 * Some backends reconcile their counters around a flush or a restart. The
 * clock above carries the monotonic clamp. A sink must not invent numbers to
 * fake monotonicity, because a fabricated position is worse than a visibly
 * jumpy one. Report what the device says.
 *
 * ### close() unblocks a write that is in flight
 *
 * A dead device is the case that matters: a blocking write against a yanked
 * USB DAC can hang without raising anything, and the only thread that could
 * rescue it is the one already blocked. A watchdog closes the sink to free it,
 * so [close] must break a pending [write] rather than wait for it.
 *
 * ## What a wrapper owes
 *
 * A sink can wrap another sink, and that is how processing is meant to be
 * added: a gain, a filter, a limiter, published separately and depending on
 * this contract alone. It works today because this is an interface, and it is
 * a trap today because the contract says nothing about what a wrapper owes.
 * Five rules, asserted by the decorator fixture beside the contract suite.
 *
 * 1. **[write] still blocks until the device took the audio.** A decorator may
 *    buffer internally, but it may not return before the frames it produced
 *    have been consumed by the sink it wraps. Returning early turns the
 *    consumer's decode loop into a busy loop and makes a stall watchdog fire
 *    during healthy playback.
 *
 * 2. **[framePosition] delegates unchanged.** It counts frames the device has
 *    played, and a decorator has played nothing. Adding its own buffered
 *    frames would report audio nobody has heard.
 *
 * 3. **A decorator that changes the frame count has to say so.** Resampling
 *    and time-stretching produce a different number of frames than they
 *    consume, so the wrapped sink's position stops counting the consumer's
 *    frames. Such a decorator either scales the position back into the
 *    consumer's frames or declares itself unusable as a clock source by
 *    withholding [Capability.DEVICE_POSITION]. There is no third option that
 *    keeps audio and video in sync.
 *
 * 4. **[flush] drops the decorator's own buffer too, and [close] closes what it
 *    wraps.** A seek that leaves stale samples in a filter plays the old
 *    position for as long as the filter is deep.
 *
 * 5. **The volume and the mute are the wrapped sink's, and so is the news of
 *    them.** [isMuted], [setMuted], [onVolumeChanged] and [onMutedChanged] have
 *    bodies here, so that an implementation written before them still compiles.
 *    A decorator that leaves them out compiles as well, and passes on
 *    capabilities that promise what it then swallows: a mute that silences
 *    nothing, and a person at the slider whom nobody hears.
 *
 * And [latencyNanos] includes the decorator's own buffer on top of what it
 * wraps. A filter that hides its depth makes every consumer's synchronisation
 * wrong by exactly that much. [writableFrames] is the same sum seen from the
 * other end: a decorator that holds frames can take its own room as well as the
 * device's, and one that holds none reports the device's unchanged. Neither may
 * report less than the sink it wraps will take, which would send a consumer
 * away while the device was waiting for audio. A decorator that changes the
 * frame count is the exception rule three already covers, and it owes the same
 * scaling here that it owes the position.
 *
 * ## What shapes it takes, asked rather than caught
 *
 * Backends do not accept the same set. libpulse has no 64-bit float at all, the
 * JavaSound fallback takes whatever the JVM's default line takes and no more,
 * and the two of them differ from what a CoreAudio unit will convert. The rest
 * of this library answers that class of question through [Capabilities] rather
 * than by failing, and this one is no different: [acceptedEncodings] is the
 * ladder a consumer walks down, and [accepts] is the whole question including
 * the channel count and the layout.
 *
 * The two are bound to [open] by contract. `accepts(format)` is true exactly
 * when `open(format)` would not throw for want of the shape, and the contract
 * suite asserts the pair against every encoding. A sink whose answer and whose
 * behaviour disagree is worse than one that only fails, because a consumer that
 * asked first has no second question to ask.
 *
 * ### Beyond stereo, the layout is a separate promise
 *
 * [Capability.CHANNEL_PLACEMENT] says whether a sink tells the device what each
 * channel is. Where it is present, [AudioFormat.layout] is honoured and a
 * layout the backend cannot express is refused by [accepts]. Where it is
 * absent, the sink hands over a channel count and nothing else, the device
 * applies its own convention, and a 5.1 stream can come out with the rears and
 * the sides exchanged. Mono and stereo are the same everywhere and need no
 * question asked. Past them, this is the question.
 *
 * ## Failure policy
 *
 * Unlike the tray and notification libraries, this one does not degrade
 * silently: an output channel that accepts writes and plays nothing is worse
 * than one that fails. [open] throws when the device cannot be opened, and the
 * backend selection above it falls back. [write] may throw when the device
 * dies mid-stream, which is the consumer's cue to run its own recovery.
 * [close] never throws, and [setVolume] is best-effort -- what it can actually
 * do is in [capabilities], not in a return value.
 */
public interface AudioSink : AutoCloseable {

    /** What this sink can do. Constant for its lifetime. */
    public val capabilities: Capabilities

    /**
     * Every encoding this sink can be opened with. Always contains
     * [PcmEncoding.S16LE], which is the floor every backend owes.
     *
     * The ladder a consumer walks down when the shape it has is not on offer,
     * and the reason it is a set rather than a probe: a decoder choosing what
     * to produce wants to choose once, before it has anything to hand over.
     */
    public val acceptedEncodings: Set<PcmEncoding>

    /**
     * Whether [open] would take this shape.
     *
     * The whole question, where [acceptedEncodings] is one part of it: a
     * backend may take an encoding and refuse the channel count beside it, or
     * take both and be unable to place the channels the layout names. False
     * here means [open] throws, and the two are asserted against each other by
     * the contract suite.
     *
     * The default answers on the encoding alone, which is the whole of it for a
     * backend that places no channels and limits no counts. A backend that
     * knows more overrides.
     */
    public fun accepts(format: AudioFormat): Boolean = format.encoding in acceptedEncodings

    /** The format currently open, or null before the first [open] and after [close]. */
    public val format: AudioFormat?

    /** True between a successful [open] and [close]. */
    public val isOpen: Boolean

    /**
     * Open the device for [format] and start it. Reopening an already-open sink
     * replaces the stream -- a consumer switching to a track at another sample
     * rate calls this again, and the previous stream and its buffered tail are
     * dropped first. The frame position restarts at zero.
     *
     * @throws AudioException when the device cannot be opened, which includes
     *   every shape [accepts] answers false for. An exception rather than an
     *   argument check, because a consumer walking down from what the media is
     *   catches what the contract promises, and an `IllegalArgumentException`
     *   goes straight past that and out of the player.
     */
    public fun open(format: AudioFormat)

    /**
     * Write interleaved PCM, blocking until the device has consumed all
     * [length] bytes. [length] must be a whole number of frames.
     *
     * @throws AudioException when the device fails mid-write.
     */
    public fun write(data: ByteArray, offset: Int, length: Int)

    /** Resume after [stop]. No-op when already running. */
    public fun start()

    /** Freeze the device and the frame position with it. No-op when already stopped. */
    public fun stop()

    /** Discard buffered-but-unplayed audio. Valid while stopped. */
    public fun flush()

    /** Sample frames the device has played since [open]. Frozen while stopped. */
    public fun framePosition(): Long

    /**
     * How far ahead of the speaker the write head currently is, in nanoseconds.
     *
     * Zero is not a backend saying it cannot tell. None of them says that:
     * every backend here reads a real number from the device or the server.
     * What a zero is, in the order a consumer should suspect them, is a sink
     * that is not open, a queue with nothing in it, and a query the server did
     * not answer.
     *
     * Which of the last two it can be follows from
     * [Capability.TOTAL_LATENCY] rather than needing a question of its own.
     * Where it is present the device's own share is there for as long as the
     * stream is, so a zero on an open sink is a query that did not answer,
     * which is transient. Where it is absent the number is what this client has
     * queued and nothing else, so a zero is an empty queue. [isOpen] separates
     * the first case from both.
     *
     * The whole path where [Capability.TOTAL_LATENCY] is present: what is
     * queued here, plus what the server holds, plus the device's own. That is
     * the number a pacer needs rather than the one that is easiest to produce,
     * and it is how a consumer finds out what its [SinkConfig.latency] request
     * was actually granted, since a profile is a request and the graph's
     * quantum is a floor under it.
     *
     * Where the capability is absent this is what the client has queued and
     * nothing else, because that backend has no way to ask the hardware. It is
     * short by a fixed amount, and a consumer must not make that amount up:
     * adding an estimate of the missing share is what gets it wrong differently
     * on every machine, which is the reason this number is specified rather
     * than left to each caller.
     */
    public fun latencyNanos(): Long

    /**
     * Whole frames the device will take right now without [write] parking.
     *
     * The other way to drive a sink. [write] blocks until the device has taken
     * everything, which is the pacing a decode loop wants and is exactly wrong
     * for a consumer that already has a loop of its own: a thread parked in a
     * write is a thread not decoding the next frame and not answering a seek.
     * Asking this first and writing no more than it says is how such a consumer
     * feeds the same sink without parking at all.
     *
     * Zero while the sink is closed and zero while the device is full, which
     * are one answer to the only question this asks: whether writing now would
     * wait. A consumer that meets a zero has something else to do and comes
     * back, which is the whole point of asking.
     *
     * A floor rather than a promise, and only under one writer. The device
     * drains on its own, so the true number can grow between the answer and the
     * write and never shrink. A sink written to from two threads has no
     * meaningful answer here at all.
     */
    public fun writableFrames(): Long

    /**
     * Times the device ran dry since [open]. Monotonic within one open.
     *
     * A low-latency target nobody can validate is a setting rather than a
     * guarantee: this is the number a consumer watches to find out that it
     * asked for too much, and backs its profile off when it climbs. The
     * vocabulary is [PcmRingBuffer]'s on purpose, which counts the same event
     * one layer up.
     *
     * Zero where the backend does not count them, which is not the same as
     * never having run dry. [Capability.UNDERRUN_COUNT] is how the two are told
     * apart.
     *
     * It counts what the backend can see, and that is not the same everywhere.
     * There are two gaps a listener hears: the device asked for audio and there
     * was too little of it, and the device asked and this client was not there
     * to answer. A backend that counts inside a callback sees the first and not
     * the second, because a callback that never ran increments nothing. Where
     * the server keeps its own account, as libpulse does and as the graph does
     * for the native path, both are reported. A consumer reading a steady zero
     * at a short profile should know which kind of backend it is asking.
     */
    public fun underrunCount(): Long

    /**
     * Linear volume in 0..1. Applied to the stream at the system level when
     * [Capability.STREAM_VOLUME] is present, to the samples otherwise. Values
     * outside the range are clamped rather than rejected.
     *
     * Linear is not what a mixer on Linux shows. A slider half way up there is
     * 0.125 here, so a slider that has to stand beside the desktop's at the same
     * height is drawn at `cbrt(volume)` and hands over its position cubed.
     *
     * For a sink in a [SinkConfig.volumeGroup] it is the group's, on every sink
     * of it.
     */
    public fun setVolume(volume: Float)

    /**
     * The volume last set, clamped. Defaults to 1.0, and a mute does not change
     * it.
     *
     * For a sink in a [SinkConfig.volumeGroup] it is the group's, whichever sink
     * it was set on, and where [Capability.VOLUME_GROUPS] is present it follows
     * somebody else who moves the slider, as a rule a person at the system's
     * mixer. Where the system remembers a slider for the group, that is known
     * once a sink of it has opened, and the answer before is 1.0.
     */
    public fun volume(): Float

    /**
     * Subscribe to the volume being changed by somebody else, as a rule a person
     * at the system's mixer who moves this stream's slider. Another program can
     * do it too, and so can a policy of the system. What the application sets
     * itself is not reported back to it.
     *
     * Also called when a sink opens in a group nobody has set a volume for and
     * the system puts its slider back where it was left. An application that
     * keeps its volumes in its own settings stores what it is told here, or it
     * would put the slider back at the next start.
     *
     * Heard while the sink is open, and only by a sink in a
     * [SinkConfig.volumeGroup] where [Capability.VOLUME_GROUPS] is present. Any
     * other never calls the handler.
     *
     * The handler runs on a thread the backend owns, so hop before touching UI
     * state. The returned function unsubscribes and is idempotent, and closing
     * the sink unsubscribes everybody.
     */
    public fun onVolumeChanged(handler: (Float) -> Unit): () -> Unit = {}

    /**
     * Whether the sink is muted, as last set. False until somebody mutes it.
     *
     * For a sink in a [SinkConfig.volumeGroup] it is the group's, whichever sink
     * it was set on, and where [Capability.VOLUME_GROUPS] is present it follows
     * somebody else who mutes the slider, as a rule a person at the system's
     * mixer, and a mute the system remembers.
     */
    public fun isMuted(): Boolean = false

    /**
     * Silence the sink or let it be heard again.
     *
     * [volume] stays what it was, so there is nothing to remember in order to
     * come back to it. It holds over a reopen, and it is not a pause: a muted
     * sink takes audio at the pace it always does and its position moves on.
     *
     * For a sink in a [SinkConfig.volumeGroup] it is the group's, on every sink
     * of it, and the mute of its slider in the system's mixer.
     *
     * For one in no group it is this sink's alone, and no mixer shows it. A mute
     * somebody sets at the mixer is another one beside it: [isMuted] does not say
     * so, and a mute taken off here leaves theirs on.
     *
     * On Linux that is silence in the samples and the server is told nothing,
     * since most servers would remember it for every application that plays the
     * same kind of sound, and start the next stream of another one silent. What
     * the server has queued already is still heard. On Windows it is the volume
     * of the one stream, because the mute there is that of the whole application.
     *
     * Until somebody calls this, nothing about a mute is sent anywhere, so an
     * application a person has muted stays muted.
     */
    public fun setMuted(muted: Boolean) {}

    /**
     * Subscribe to the sink being muted or unmuted by somebody else, as a rule a
     * person at the system's mixer, on the terms of [onVolumeChanged]. So a sink
     * in no group never calls the handler, whoever mutes its stream.
     */
    public fun onMutedChanged(handler: (Boolean) -> Unit): () -> Unit = {}

    /**
     * Release the device. Idempotent, never throws, and unblocks any [write]
     * currently in flight.
     */
    override fun close()
}

/** Raised when a device cannot be opened or fails mid-stream. */
public class AudioException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
