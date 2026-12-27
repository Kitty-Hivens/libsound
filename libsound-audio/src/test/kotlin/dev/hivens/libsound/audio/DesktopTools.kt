package dev.hivens.libsound.audio

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The desktop's own command line, as a second opinion on what a sink says of itself. */
internal object DesktopTools {

    /** What [words] printed. One that hangs fails the test that ran it and not the whole build. */
    fun run(vararg words: String): String {
        val process = ProcessBuilder(*words).redirectErrorStream(true).start()
        val printed = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().use { it.readText() } }
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw AssertionError("${words.joinToString(" ")} gave no answer within $TIMEOUT_SECONDS s")
        }
        return printed.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    /**
     * Gives the session manager the time to take note of a volume or a mute.
     *
     * It hears that something has changed and asks the stream what it is, and
     * for one that was closed in between it keeps what it had.
     */
    fun awaitNoted() = Thread.sleep(NOTED_MILLIS)

    private const val TIMEOUT_SECONDS = 10L

    private const val NOTED_MILLIS = 150L
}
