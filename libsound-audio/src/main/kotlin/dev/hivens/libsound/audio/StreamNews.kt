package dev.hivens.libsound.audio

/**
 * Waits until the connection this server is read over has heard of [write],
 * which another one has just been told is done, and answers what came of it.
 *
 * Both Linux mixers write over one connection and listen on another. A stream
 * that is read before the news has got there seems to be where it was, or part
 * of the way where a mute and a volume come one after the other. Either would be
 * taken for somebody else's doing.
 *
 * So what is waited for is what was asked for, and nothing else counts as news
 * before the time is up. What is still where it was [before] by then has not
 * been carried out, or may still be: [StreamAnswer.NONE]. A stream that takes a
 * volume and does nothing about it, as one of encoded audio does, ends here too.
 * What is anywhere else has been moved on by somebody.
 */
internal fun <L : Any> StreamServer<L>.heardOf(
    write: StreamWrite<L>,
    before: StreamReading<L>?,
    nanoTime: () -> Long = System::nanoTime,
    pause: (Long) -> Unit = ::pauseFor,
): StreamAnswer {
    val deadline = nanoTime() + NEWS_NANOS
    while (true) {
        val readings = read(setOf(write.id)) ?: return StreamAnswer.NONE
        // Gone, which the next look finds as well.
        val now = readings.singleOrNull() ?: return StreamAnswer.TAKEN
        val hasLevel = write.level == null || isAt(now.level, write.level)
        val hasMute = write.muted == null || now.muted == write.muted
        if (hasLevel && hasMute) return StreamAnswer.TAKEN
        if (nanoTime() >= deadline) {
            val isOldLevel = !hasLevel && (before?.level == null || isAt(now.level, before.level))
            val isOldMute = !hasMute && (before == null || now.muted == before.muted)
            return if (isOldLevel || isOldMute) StreamAnswer.NONE else StreamAnswer.TAKEN
        }
        pause(NEWS_POLL_NANOS)
    }
}

private fun <L : Any> StreamServer<L>.isAt(level: L?, expected: L): Boolean = level != null && isSame(level, expected)

/** Many times what one connection is behind another, and short enough to be waited for under a lock. */
private const val NEWS_NANOS = 200_000_000L

private const val NEWS_POLL_NANOS = 1_000_000L
