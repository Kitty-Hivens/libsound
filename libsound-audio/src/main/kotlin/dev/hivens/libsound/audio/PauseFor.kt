package dev.hivens.libsound.audio

import java.util.concurrent.TimeUnit

/**
 * Sleeps for all of [nanos], on an interrupted thread too, and leaves it
 * interrupted.
 *
 * A close is often run by such a thread, and a wait that threw in the middle of
 * a change would leave the change made and nobody knowing of it.
 */
internal fun pauseFor(nanos: Long) {
    val deadline = System.nanoTime() + nanos
    var isInterrupted = false
    while (true) {
        val left = deadline - System.nanoTime()
        if (left <= 0) break
        try {
            TimeUnit.NANOSECONDS.sleep(left)
        } catch (_: InterruptedException) {
            isInterrupted = true
        }
    }
    if (isInterrupted) Thread.currentThread().interrupt()
}
