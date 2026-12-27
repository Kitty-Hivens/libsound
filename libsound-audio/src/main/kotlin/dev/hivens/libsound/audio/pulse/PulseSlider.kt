package dev.hivens.libsound.audio.pulse

import dev.hivens.libsound.audio.GroupVolume
import dev.hivens.libsound.audio.GroupVolumes
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/**
 * One stream under the slider of its volume group.
 *
 * Called under the mainloop lock throughout. What the server says arrives on the
 * mainloop's own thread, where waiting or taking that lock again aborts the
 * process, so only [settle] waits and it is the opener who calls it.
 */
internal class PulseSlider(
    private val pulse: PulseContext,
    private val group: GroupVolume,
    /** Who asked to be told when somebody else moves it. */
    val handlers: GroupVolumes.Handlers,
    private val sinkInputs: PulseSinkInputEvents,
) : GroupVolume.Member {

    private val log = LoggerFactory.getLogger("libsound.Pulse")

    private val lib = pulse.lib

    private val turns = PulseVolumeTurns(::read, ::write)

    /** The sink input the stream is on the server, or none while there is no stream. */
    @Volatile
    private var index = PulseAbi.INVALID_INDEX

    @Volatile
    private var channels = 0

    /** False until the stream is in the group, when a change is the server putting back what it remembers. */
    @Volatile
    private var settled = false

    /**
     * Every channel as somebody else last left it with something to hear in it,
     * which is where the balance comes from: a stream turned down to nothing has
     * none. Kept over a reopen.
     */
    @Volatile
    private var balance: IntArray? = null

    private val sinkInputStub: MemorySegment by lazy { PulseShapes.SLIDER_SINK_INPUT.stub(this, lib.arena) }

    private val controlSetStub: MemorySegment by lazy { PulseShapes.SLIDER_CONTROL_SET.stub(this, lib.arena) }

    val volume: Float get() = group.volume ?: 1f

    val muted: Boolean get() = group.muted ?: false

    /** The application's own choice. */
    fun set(volume: Float) = group.set(volume)

    /** The application's own choice. */
    fun setMuted(muted: Boolean) = group.setMuted(muted)

    /**
     * Brings a new stream to the group's volume and mute, or the group to the
     * stream's where it has none yet. The lock is held once, since the wait
     * gives it up.
     *
     * The server is asked first in both cases, because the balance a person gave
     * an earlier stream is in what it remembers. It may have nothing to say yet
     * about a stream it has only just made, and then [hear] does this part.
     */
    fun settle(index: Int, channels: Int) {
        this.index = index
        this.channels = channels
        turns.reset()
        sinkInputs.listen(index, turns::stir)
        turns.look()
        while (turns.waiting && isConnected()) pulse.await()
        // Closed by another thread in the meantime.
        if (this.index == PulseAbi.INVALID_INDEX) return
        val given = turns.levels
        // pipewire-pulse fills a volume it remembers for fewer channels up with
        // silence, which as a balance would mute the channels it has no word on.
        if (balance == null && given != null && given.last() > 0) balance = given
        settled = true
        group.join(this)
        val wanted = group.volume
        when {
            wanted != null -> play(wanted)
            given != null -> group.moved(volumeAt(given.max()), this)
        }
        val wantedMute = group.muted
        val givenMute = turns.muted
        when {
            wantedMute != null -> mute(wantedMute)
            givenMute != null -> group.foundMuted(givenMute, this)
        }
    }

    /** The stream is going, and what the server still has to say about it is let pass. */
    fun leave() {
        if (index == PulseAbi.INVALID_INDEX) return
        group.leave(this)
        sinkInputs.forget(index)
        index = PulseAbi.INVALID_INDEX
        settled = false
        turns.reset()
    }

    /**
     * With the balance a person gave the stream.
     *
     * One past full counts as full, so a person who turned the stream up past
     * 100 percent keeps that until the application asks for less. Silence is not
     * less: an application that mutes by it comes back to where it was.
     */
    override fun play(volume: Float) {
        val wanted = levelOf(volume)
        val full = PulseAbi.VOLUME_NORM
        val shape = balance?.takeIf { it.size == channels } ?: IntArray(channels) { full }
        if (shape.max() > full) {
            if (PulseVolumeTurns.isSame(wanted, full)) return turns.send(shape)
            if (wanted > 0) balance = scaled(shape, full)
        }
        turns.send(scaled(shape, wanted))
    }

    /** [levels] with the loudest of them at [loudest] and the rest in proportion. */
    private fun scaled(levels: IntArray, loudest: Int): IntArray {
        val now = levels.max()
        return IntArray(levels.size) { (levels[it].toLong() * loudest / now).toInt() }
    }

    /** The other stream channel for channel, so that its balance comes along. */
    override fun follow(volume: Float, leader: GroupVolume.Member) {
        val theirs = (leader as? PulseSlider)?.turns?.levels
        if (theirs == null || theirs.size != channels) return play(volume)
        if (theirs.max() > 0) balance = theirs
        turns.follow(theirs)
    }

    override fun moved(volume: Float) = handlers.tellVolume(volume)

    override fun mute(muted: Boolean) {
        val number = turns.sendMute(muted) ?: return
        expect(
            number,
            lib.handle("pa_context_set_sink_input_mute").invokeExact(
                pulse.context, index, if (muted) 1 else 0, controlSetStub, MemorySegment.ofAddress(number),
            ) as MemorySegment,
        )
    }

    override fun muteChanged(muted: Boolean) = handlers.tellMute(muted)

    private fun write(number: Long, levels: IntArray) = Arena.ofConfined().use { call ->
        val cvolume = call.allocate(PulseAbi.CVOLUME_SIZE, 4)
        cvolume.set(ValueLayout.JAVA_BYTE, PulseAbi.CVOLUME_CHANNELS, levels.size.toByte())
        MemorySegment.copy(levels, 0, cvolume, ValueLayout.JAVA_INT, PulseAbi.CVOLUME_VALUES, levels.size)
        expect(
            number,
            lib.handle("pa_context_set_sink_input_volume").invokeExact(
                pulse.context, index, cvolume, controlSetStub, MemorySegment.ofAddress(number),
            ) as MemorySegment,
        )
    }

    private fun read(number: Long) = expect(
        number,
        lib.handle("pa_context_get_sink_input_info")
            .invokeExact(pulse.context, index, sinkInputStub, MemorySegment.ofAddress(number)) as MemorySegment,
    )

    /** The answer to [op] comes to a callback, and one that never went out has none to come. */
    private fun expect(number: Long, op: MemorySegment) {
        pulse.releaseOperation(op)
        if (op.address() == 0L) turns.answer(number)
    }

    // Public rather than internal although nothing outside calls them: Kotlin
    // mangles an internal name and findVirtual looks up what is written.

    /** Our sink input and then the end of the answer, or only the end where there is none. */
    fun onSinkInput(unusedContext: MemorySegment, info: MemorySegment, eol: Int, userData: MemorySegment) {
        runCatching {
            if (eol != 0) {
                turns.answer(userData.address())
                if (!settled) pulse.signal()
                return@runCatching
            }
            if (info.address() == 0L) return@runCatching
            val head = info.reinterpret(PulseAbi.SINK_INPUT_HEAD)
            hear(
                userData.address(),
                head.asSlice(PulseAbi.SINK_INPUT_VOLUME, PulseAbi.CVOLUME_SIZE),
                head.get(ValueLayout.JAVA_INT, PulseAbi.SINK_INPUT_MUTE) != 0,
            )
        }.onFailure { log.warn("sink input callback threw: {}", it.message) }
    }

    fun onControlSet(unusedContext: MemorySegment, success: Int, userData: MemorySegment) {
        runCatching {
            if (success == 0) log.debug("the server refused a volume or a mute: {}", pulse.lastError())
            turns.answer(userData.address())
        }.onFailure { log.warn("volume callback threw: {}", it.message) }
    }

    private fun hear(number: Long, cvolume: MemorySegment, muted: Boolean) {
        // None is what a stream that has only just appeared can carry.
        val count = cvolume.get(ValueLayout.JAVA_BYTE, PulseAbi.CVOLUME_CHANNELS).toInt()
        if (count !in 1..PulseAbi.CHANNELS_MAX) return
        val levels = cvolume.asSlice(PulseAbi.CVOLUME_VALUES, count * ValueLayout.JAVA_INT.byteSize())
            .toArray(ValueLayout.JAVA_INT)
        val news = turns.hear(number, levels, muted)
        if (!settled) return
        if (news.volume) {
            val loudest = levels.max()
            if (loudest > 0) balance = levels
            group.moved(volumeAt(loudest), this)
        }
        if (news.mute) group.foundMuted(muted, this)
    }

    /**
     * What [level] is to the application: the group's own number where that is
     * what it comes to, since the server's scale does not give it back exactly.
     */
    private fun volumeAt(level: Int): Float {
        val capped = minOf(level, PulseAbi.VOLUME_NORM)
        group.volume?.let { if (PulseVolumeTurns.isSame(levelOf(it), capped)) return it }
        return (lib.handle("pa_sw_volume_to_linear").invokeExact(capped) as Double).toFloat()
    }

    private fun levelOf(volume: Float): Int =
        lib.handle("pa_sw_volume_from_linear").invokeExact(volume.toDouble()) as Int

    private fun isConnected(): Boolean =
        (lib.handle("pa_context_get_state").invokeExact(pulse.context) as Int) == PulseAbi.CONTEXT_READY
}
