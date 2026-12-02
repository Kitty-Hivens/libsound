package dev.hivens.libsound.audio

import dev.hivens.libsound.BufferLimits
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.SourceConfig
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Where a buffer depth [BufferLimits] had to change is said out loud.
 *
 * The rule itself lives in the core module, which has no logger to say it with,
 * so every backend calls this as it hands out a stream. Once per number rather
 * than once per stream: a player opens a sink for every track, and the same
 * mistaken config would otherwise put the same line in the log for each one.
 */
internal object BufferRequests {

    private val log = LoggerFactory.getLogger("libsound.Buffer")

    /** Every requested depth already reported, so each is reported once. */
    private val reported = ConcurrentHashMap.newKeySet<Long>()

    fun note(config: SinkConfig) = note(config.bufferNanos, config.effectiveBufferNanos)

    fun note(config: SourceConfig) = note(config.bufferNanos, config.effectiveBufferNanos)

    /** Also for a backend's own default, which takes the same rule as a config's. */
    fun note(requested: Long?, effective: Long?) {
        if (requested == null || requested == effective) return
        if (!reported.add(requested)) return
        if (effective == null) {
            log.warn(
                "bufferNanos = {} names no buffer depth, so it is ignored and the default for this stream applies",
                requested,
            )
        } else {
            log.warn(
                "bufferNanos = {} is outside {}..{}, so {} is used instead",
                requested, BufferLimits.MIN_NANOS, BufferLimits.MAX_NANOS, effective,
            )
        }
    }
}
