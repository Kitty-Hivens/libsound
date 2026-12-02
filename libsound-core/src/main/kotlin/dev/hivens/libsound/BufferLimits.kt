package dev.hivens.libsound

/**
 * The range a caller's own buffer depth is held to.
 *
 * [SinkConfig.bufferNanos] and [SourceConfig.bufferNanos] take any number, and
 * each backend used to make its own sense of one outside a sensible range: a
 * zero or a negative came out as one frame on one backend and as a ring of four
 * thousand on another, and a large enough number overflowed the byte count it
 * was turned into. One config then asked four backends for four different
 * buffers, none of them the one requested. This is the rule they share instead.
 *
 * Corrected rather than refused. A config that is already published cannot
 * start throwing where it used to answer, and a buffer depth is a request a
 * server meets as best it can in any case. What a correction is not is silent:
 * the backend that receives one says so in its log, once for each number it
 * had to change.
 *
 * What a backend builds around the corrected number is still its own. A ring
 * has to hold a whole device period, and a graph's quantum is a floor no client
 * gets under by asking, so the depth that comes back can be longer than the one
 * asked for. That is the granted number, and [AudioSink.latencyNanos] reports it.
 */
public object BufferLimits {

    /**
     * 1 ms. A fifth of [LatencyProfile.LOWEST], so no depth a caller meant is
     * raised by it, and a number below it is a unit mistake far more often than
     * a request.
     */
    public const val MIN_NANOS: Long = 1_000_000L

    /**
     * 2 s. Ten times [LatencyProfile.RELAXED], and far inside the range where
     * the byte count of a buffer still fits the integer every backend sizes it
     * with, at any rate and channel count a format can name.
     */
    public const val MAX_NANOS: Long = 2_000_000_000L

    /**
     * What a requested depth becomes.
     *
     * Raised to [MIN_NANOS] or lowered to [MAX_NANOS] where it falls outside
     * them, and null where it is zero or less. Those name no depth at all, so
     * the request is treated as absent: the config's [LatencyProfile] applies,
     * or the backend's own default where it does not take a profile.
     */
    public fun hold(requested: Long): Long? = when {
        requested <= 0L -> null
        requested < MIN_NANOS -> MIN_NANOS
        requested > MAX_NANOS -> MAX_NANOS
        else -> requested
    }
}
