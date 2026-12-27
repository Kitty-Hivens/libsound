package dev.hivens.libsound.audio.wasapi

import java.util.concurrent.CopyOnWriteArrayList

/**
 * The rows one backend has in the system's mixer, for the mute they have in
 * common.
 *
 * A person who mutes an application means all of it. The mute belongs to a
 * session, and here every stream has one, so the next stream would come out loud
 * in the middle of the silence that was asked for.
 */
internal class WasapiRows {

    private val open = CopyOnWriteArrayList<WasapiSink>()

    /** Whether the last row to go was muted, which is what there is to go by once none is left. */
    @Volatile
    private var leftMuted = false

    /** Whether every row is muted, so that one that opens beside them has to be. */
    fun areMuted(): Boolean = if (open.isEmpty()) leftMuted else open.all { it.isRowMuted() }

    fun join(sink: WasapiSink) {
        open.addIfAbsent(sink)
    }

    fun leave(sink: WasapiSink, muted: Boolean) {
        if (open.remove(sink) && open.isEmpty()) leftMuted = muted
    }
}
