package dev.hivens.libsound.audio

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow

/**
 * One application's row in the desktop's mixer, read and moved with `pactl`.
 *
 * Asked of the server and not of the sink or the source, which answer with the
 * volume they were told whatever the row says. Volumes are linear here, which
 * is the library's scale: the server prints its own, whose cube they are.
 */
internal class PulseRow private constructor(
    private val application: String,
    private val list: String,
    private val title: String,
    private val setter: String,
) {

    fun shouldBeAt(expected: Float) {
        shouldSettle("$expected", { "${volumeIn(row())}" }) { abs(volumeIn(row()) - expected) < TOLERANCE }
    }

    /** What a person does with the slider. */
    fun moveTo(volume: Float) {
        pactl(setter, index(), (volume.toDouble().pow(1.0 / 3) * FULL).toInt().toString())
        shouldBeAt(volume)
    }

    /** The slider of every channel on its own, in the server's own numbers. */
    fun moveChannelsTo(vararg levels: Int) {
        pactl(setter, index(), *levels.map { "$it" }.toTypedArray())
        channelsShouldSettleAt(*levels)
    }

    /** What a slider sends while a person has hold of it: one place after another, whether or not any holds. */
    fun dragThrough(levels: Iterable<Int>) {
        val index = index()
        levels.forEach { pactl(setter, index, "$it") }
    }

    fun channelsShouldSettleAt(vararg levels: Int) {
        shouldSettle("${levels.toList()}", { "${levelsIn(row())}" }) { isAt(row(), *levels) }
    }

    /** The two lines of the row that say how loud the server plays it. */
    fun volumesAndMute(): List<String> =
        row().lines().map { it.trim() }.filter { it.startsWith("Volume:") || it.startsWith("Mute:") }

    /** Where every channel is, in the server's own numbers. */
    fun channels(): List<Int> = levelsIn(row())

    /** The same, or null once it is muted. Both out of one answer, since the two can change together. */
    fun channelsUnlessMuted(): List<Int>? = row().let { if (isMuted(it)) null else levelsIn(it) }

    /** What a person does with the mute beside the slider. */
    fun press(muted: Boolean) {
        pactl(setter.replace("volume", "mute"), index(), if (muted) "1" else "0")
        shouldBeMuted(muted)
    }

    fun isMuted(): Boolean = isMuted(row())

    private fun isMuted(entry: String): Boolean = entry.lines().any { it.trim() == "Mute: yes" }

    fun shouldBeMuted(expected: Boolean) {
        shouldSettle("mute: $expected", { "mute: ${isMuted()}" }) { isMuted() == expected }
    }

    fun isListed(): Boolean = levelsIn(rows().firstOrNull().orEmpty()).any { it > 0 }

    /** Waited for, because another connection hears of a change a moment after the one that made it. */
    private fun shouldSettle(expected: String, seen: () -> String, holds: () -> Boolean) {
        val deadline = System.nanoTime() + SETTLE_TIMEOUT_NANOS
        while (!holds() && System.nanoTime() < deadline) Thread.sleep(50)
        withClue("the mixer has $application at ${seen()} and not at $expected") { holds() shouldBe true }
    }

    private fun index(): String = checkNotNull(Regex("^(\\d+)").find(row())) { "a row with no index" }.groupValues[1]

    private fun row(): String = rows().single()

    private fun rows(): List<String> = pactl("list", list).split("$title #").filter {
        "application.name = \"$application\"" in it
    }

    companion object {
        private const val FULL = 65_536
        private const val TOLERANCE = 0.01f
        private const val SETTLE_TIMEOUT_NANOS = 5_000_000_000L

        fun playing(application: String): PulseRow =
            PulseRow(application, "sink-inputs", "Sink Input", "set-sink-input-volume")

        fun recording(application: String): PulseRow =
            PulseRow(application, "source-outputs", "Source Output", "set-source-output-volume")

        /**
         * Puts every row that says [mark] anywhere at full and unmuted, for a
         * test to do before it closes a stream it has moved.
         *
         * PulseAudio, and WirePlumber up to 0.5.14, remember what a stream was at
         * for every application of the same role, and so for the tests that
         * follow.
         */
        fun leaveAtFull(mark: String) {
            var found = false
            for ((list, title, setter) in listOf(
                Triple("sink-inputs", "Sink Input", "set-sink-input"),
                Triple("source-outputs", "Source Output", "set-source-output"),
            )) {
                pactl("list", list).split("$title #").drop(1).filter { mark in it }.forEach { entry ->
                    val index = checkNotNull(Regex("^(\\d+)").find(entry)) { "a row with no index" }.groupValues[1]
                    pactl("$setter-volume", index, "$FULL")
                    pactl("$setter-mute", index, "0")
                    found = true
                }
            }
            if (found) DesktopTools.awaitNoted()
        }

        /**
         * Skips where nothing hands a new stream the volume its application was
         * left at. WirePlumber does behind pipewire-pulse, and on PulseAudio it
         * is a module a server can run without.
         */
        fun assumeRemembered() =
            Assumptions.assumeTrue(isRemembered(), "this server does not remember a volume per application")

        fun isRemembered(): Boolean =
            "on PipeWire" in pactl("info") || "module-stream-restore" in pactl("list", "modules", "short")

        /** The volume of every channel in one entry of a `pactl list`. */
        fun levelsIn(entry: String): List<Int> {
            val line = entry.lines().firstOrNull { it.trim().startsWith("Volume:") }.orEmpty()
            return Regex(": +(\\d+) /").findAll(line).map { it.groupValues[1].toInt() }.toList()
        }

        /** The first channel of one entry, on the library's scale. */
        private fun volumeIn(entry: String): Float {
            val level = checkNotNull(levelsIn(entry).firstOrNull()) { "a row with no volume" }
            return (level.toDouble() / FULL).pow(3).toFloat()
        }

        /** Two units of leeway, for a server that keeps volumes as floats and rounds them back. */
        fun isAt(entry: String, vararg levels: Int): Boolean {
            val seen = levelsIn(entry)
            return seen.size == levels.size && seen.zip(levels.toList()).all { (has, wants) -> abs(has - wants) <= 2 }
        }

        fun pactl(vararg words: String): String {
            val process = ProcessBuilder(listOf("pactl") + words).redirectErrorStream(true)
                .apply { environment()["LC_ALL"] = "C" }
                .start()
            return process.inputStream.bufferedReader().use { it.readText() }
                .also { process.waitFor(5, TimeUnit.SECONDS) }
        }
    }
}
