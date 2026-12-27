package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import kotlin.concurrent.thread

private const val RACES = 60

/** How far into an open the latest of the closes comes, which is past the end of one. */
private const val SPREAD_NANOS = 12_000_000L

/**
 * Closes a sink from another thread at a different moment of each open, from the
 * first line to after the last.
 */
internal fun closeWhileOpening(sink: () -> AudioSink) {
    closeWhileOpening(sink) { it.open(AudioFormat(48_000, 2)) }
}

/**
 * The same for a sink or a source in whatever state [channel] hands it over, so
 * that an open can be a second one. Answers with what each open threw, or null
 * for one that got through.
 */
internal fun <T : AutoCloseable> closeWhileOpening(channel: () -> T, open: (T) -> Unit): List<Throwable?> =
    List(RACES) { round ->
        val raced = channel()
        val closer = thread {
            val at = System.nanoTime() + SPREAD_NANOS * round / RACES
            while (System.nanoTime() < at) Thread.onSpinWait()
            raced.close()
        }
        val outcome = runCatching { open(raced) }.exceptionOrNull()
        closer.join()
        outcome
    }
