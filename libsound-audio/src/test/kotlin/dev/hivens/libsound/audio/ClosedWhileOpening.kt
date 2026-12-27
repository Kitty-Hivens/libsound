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
internal fun closeWhileOpening(sink: () -> AudioSink) = repeat(RACES) { round ->
    val raced = sink()
    val closer = thread {
        val at = System.nanoTime() + SPREAD_NANOS * round / RACES
        while (System.nanoTime() < at) Thread.onSpinWait()
        raced.close()
    }
    runCatching { raced.open(AudioFormat(48_000, 2)) }
    closer.join()
}
