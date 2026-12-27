package dev.hivens.libsound

/**
 * How long the path from a write to the speaker is allowed to be.
 *
 * A named target rather than a number, because most callers know what they are
 * building and not what a buffer should be. [SinkConfig.bufferNanos] stays as
 * the escape hatch for the caller that does know exactly.
 *
 * ## A request and a ceiling, not a promise
 *
 * What a client asks for is what the sound server tries to reach, and what it
 * actually gets is a property of the machine. PipeWire runs everything on a
 * device at one quantum, and takes the shortest that any running stream there
 * asks for, rounded down to a power of two and held between
 * `clock.min-quantum` and `clock.max-quantum`. So a short profile is not this
 * stream's alone. At 48 kHz [LOW] takes a device from the default of 1024
 * frames to 256 and [LOWEST] takes it to 128, for every application playing
 * through it, until this stream is stopped or closed. Through libpulse the
 * server asks on the stream's behalf and never for less than 256, which is what
 * [BALANCED] already gets there. That is the ordinary way
 * to ask and nothing is forced, but the machine wakes more often for it, and a
 * program that was comfortable at 1024 can start to crackle. The longest
 * profile that does the job is the right one.
 *
 * The floor is `clock.min-quantum`, which is 32 frames as shipped and 1024 in a
 * virtual machine, where [LOW] and [LOWEST] leave the device as it was. The
 * native PipeWire backend has another one of its own: what it queues in front of
 * the device is never shorter than 4096 frames, 85 ms at 48 kHz, so everything
 * below [RELAXED] is equally long there and only the quantum differs.
 *
 * So a sink reports what it was granted, through [AudioSink.latencyNanos], and
 * the libpulse one in a line of log at open as well. A consumer that asked for [LOWEST] and got a
 * longer path can find that out without a packet trace, and a settings screen
 * can say why the lowest setting is unavailable rather than letting a user pick
 * one that crackles.
 *
 * At 48 kHz these are, in frames: 9600, 1920, 480 and 240.
 */
public enum class LatencyProfile(
    /**
     * The buffer this profile asks for. A request and a ceiling rather than a
     * promise: the quantum the graph settles on is a floor under it, and what
     * was granted is what [AudioSink.latencyNanos] reports once the stream is
     * open.
     */
    public val targetNanos: Long,
) {

    /** 200 ms. Never underruns. For a file player nobody is interacting with. */
    RELAXED(200_000_000L),

    /** 40 ms. Video sync and music. The default. */
    BALANCED(40_000_000L),

    /** 10 ms. A keypress is heard as a keypress. */
    LOW(10_000_000L),

    /**
     * 5 ms. What the machine can do, and it will underrun on a busy one.
     *
     * Worth pairing with [SinkConfig.realtime]: at this depth the writing
     * thread has about five milliseconds to wake, and an ordinary JVM thread
     * competing with a compile or a game loop will be late. Every time it is
     * late the audio underruns, which [AudioSink.underrunCount] is there to
     * make visible.
     */
    LOWEST(5_000_000L),
}
