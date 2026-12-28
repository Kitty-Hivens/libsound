package dev.hivens.libsound

/**
 * How a [VolumeMixer.hush] comes on and goes away again, where it should not do
 * so all at once.
 *
 * The steps are equal in decibels, which is what sounds even. Silence is
 * reached from 60 dB down, where little is left to hear, and is a mute from
 * there.
 */
public data class Fade(
    /** How long the whole way takes, in milliseconds. Zero is no fade. */
    public val millis: Long,
    /**
     * In how many steps, or null to leave it to the library, which takes one for
     * about every 20 ms.
     *
     * Each step is a request to the sound server for every stream, and every
     * mixer on the desktop hears of it. So a number that comes to more than one
     * step in [SHORTEST_STEP_MILLIS] is lowered to that, and the mixer says so
     * in its log. What is used is [effectiveSteps].
     */
    public val steps: Int? = null,
) {
    init {
        require(millis >= 0) { "millis must not be negative" }
        require(steps == null || steps > 0) { "steps must be more than none" }
    }

    /** The number of steps this fade is made in. */
    public val effectiveSteps: Int
        get() {
            val most = (millis / SHORTEST_STEP_MILLIS).coerceIn(1, Int.MAX_VALUE.toLong())
            return (steps?.toLong() ?: (millis / USUAL_STEP_MILLIS)).coerceIn(1, most).toInt()
        }

    /** What the number of steps is held to. */
    public companion object {
        /** 10 ms, about as often as a fast mouse moves a slider. */
        public const val SHORTEST_STEP_MILLIS: Long = 10

        private const val USUAL_STEP_MILLIS = 20L
    }
}

/**
 * Streams that are turned down for as long as this is open. What
 * [VolumeMixer.hush] returns, and where it is described.
 */
public interface Hush : AutoCloseable {

    /**
     * Give everything back, with the same fade the hush began with.
     *
     * Returns at once where there is a fade, which goes on by itself. A stream
     * that another hush still holds goes back only as far as that one lets it.
     * Idempotent, never throws, and does nothing once [VolumeMixer.restoreAll]
     * or [VolumeMixer.close] has given everything back already.
     */
    override fun close()
}
