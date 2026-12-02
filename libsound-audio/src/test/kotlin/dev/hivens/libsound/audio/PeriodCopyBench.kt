package dev.hivens.libsound.audio

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/**
 * What the extra copy in a PipeWire period costs, timed, before anything is
 * changed to remove it.
 *
 * `PipeWireSink.fill` takes a period out of the ring into a scratch array and
 * then copies the scratch into the buffer the graph mapped, and the capture side
 * does the same in reverse. Taking the ring straight into the mapped buffer
 * would save the second copy, at the price of a `ByteBuffer` path through the
 * core module, whose Java 17 floor has no `MemorySegment`, and a cache of those
 * buffers on the graph's own thread. This stand says what the second copy is
 * worth, so that price is paid for a number rather than for a principle.
 *
 * Both paths copy out of a heap array the way the ring does and into native
 * memory the way a mapped buffer is, interleaved round by round in one JVM, at
 * the period sizes a graph runs. The last column is the saved time as a share
 * of the period itself, which is the budget the callback lives in.
 *
 * Not a test and never a gate, for the reason [ProfileDecodeBench] gives.
 *
 *   LIBSOUND_BENCH=1 ./gradlew :libsound-audio:test --tests '*PeriodCopyBench' --rerun
 */
@EnabledIfEnvironmentVariable(named = "LIBSOUND_BENCH", matches = "1")
class PeriodCopyBench {

    @Test
    fun `time one copy per period against two`() {
        val report = StringBuilder()
        report.appendLine("one PipeWire period of stereo f32 at 48 kHz, ns per period, median of $ROUNDS interleaved rounds")
        report.appendLine("java ${System.getProperty("java.vm.version")} on ${System.getProperty("os.arch")}")
        report.appendLine(
            String.format("%-8s %12s %12s %12s %12s", "frames", "two copies", "one copy", "saved", "of period"),
        )
        Arena.ofConfined().use { arena ->
            for (frames in PERIOD_FRAMES) {
                val bytes = frames * BYTES_PER_FRAME
                val ring = ByteArray(bytes) { it.toByte() }
                val scratch = ByteArray(bytes)
                val mapped = arena.allocate(bytes.toLong(), 8)

                val twoCopies = {
                    System.arraycopy(ring, 0, scratch, 0, bytes)
                    MemorySegment.copy(scratch, 0, mapped, ValueLayout.JAVA_BYTE, 0L, bytes)
                }
                val oneCopy = {
                    MemorySegment.copy(ring, 0, mapped, ValueLayout.JAVA_BYTE, 0L, bytes)
                }
                repeat(WARMUP) {
                    twoCopies()
                    oneCopy()
                }
                val two = LongArray(ROUNDS)
                val one = LongArray(ROUNDS)
                for (round in 0 until ROUNDS) {
                    if (round % 2 == 0) {
                        two[round] = perCall(twoCopies)
                        one[round] = perCall(oneCopy)
                    } else {
                        one[round] = perCall(oneCopy)
                        two[round] = perCall(twoCopies)
                    }
                }
                val twoNs = median(two)
                val oneNs = median(one)
                val periodNs = frames * 1_000_000_000L / SAMPLE_RATE
                report.appendLine(
                    String.format(
                        "%-8d %12d %12d %12d %11.4f%%",
                        frames, twoNs, oneNs, twoNs - oneNs, (twoNs - oneNs) * 100.0 / periodNs,
                    ),
                )
                // Read, so neither copy can be dropped as unused.
                check(mapped.get(ValueLayout.JAVA_BYTE, (bytes - 1).toLong()) == ring[bytes - 1])
            }
        }
        print(report)
        File("build/bench").mkdirs()
        File("build/bench/period-copy.txt").writeText(report.toString())
    }

    private inline fun perCall(body: () -> Unit): Long {
        val started = System.nanoTime()
        repeat(BATCH) { body() }
        return (System.nanoTime() - started) / BATCH
    }

    private fun median(values: LongArray): Long = values.sorted()[values.size / 2]

    private companion object {
        /** From the shortest quantum a graph is set to, to the scratch's own ceiling. */
        val PERIOD_FRAMES = intArrayOf(64, 256, 1_024, 8_192)
        const val BYTES_PER_FRAME = 8
        const val SAMPLE_RATE = 48_000L
        const val WARMUP = 50_000
        const val ROUNDS = 9
        const val BATCH = 20_000
    }
}
