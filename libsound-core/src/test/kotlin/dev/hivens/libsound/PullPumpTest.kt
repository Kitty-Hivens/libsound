package dev.hivens.libsound

import dev.hivens.libsound.testing.FakeAudioSink
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PullPumpTest {

    private val format = AudioFormat(48_000)

    /** A sink with room for a whole test, so nothing parks on the buffer. */
    // `also`, not `apply`: inside `apply` the receiver's own nullable `format`
    // shadows this class's, and the sink would be opened with itself.
    private fun openSink() = FakeAudioSink(bufferFrames = 480_000).also { it.open(format) }

    @Test
    fun `the pump drives a source into the sink`() {
        val sink = openSink()
        val reads = CountDownLatch(4)
        val source = PcmSource { dst, offset, length ->
            dst.fill(0x11, offset, offset + length)
            reads.countDown()
            length
        }

        PullPump(sink, source).use { pump ->
            pump.start()
            reads.await(5, TimeUnit.SECONDS) shouldBe true
        }

        val captured = sink.capturedBytes()
        captured.isNotEmpty() shouldBe true
        captured.all { it == 0x11.toByte() } shouldBe true
        sink.close()
    }

    @Test
    fun `a short read is padded with silence rather than shortening the period`() {
        // Handing the device less than a period is what produces a click. The
        // gap is audible either way, and silence keeps the frame count -- and
        // therefore the clock -- honest.
        val sink = openSink()
        val reads = CountDownLatch(3)
        val source = PcmSource { dst, offset, length ->
            val half = (length / 2) - (length / 2) % format.bytesPerFrame
            dst.fill(0x22, offset, offset + half)
            reads.countDown()
            half
        }

        PullPump(sink, source).use { pump ->
            pump.start()
            reads.await(5, TimeUnit.SECONDS) shouldBe true
            pump.silenceFrames shouldBeGreaterThan 0L
        }
        sink.close()
    }

    @Test
    fun `end of stream stops the pump`() {
        val sink = openSink()
        val calls = AtomicInteger(0)
        val source = PcmSource { _, _, _ ->
            if (calls.incrementAndGet() >= 3) -1 else 0
        }

        PullPump(sink, source).use { pump ->
            pump.start()
            awaitEnd(pump)
            pump.failure shouldBe null
        }
        sink.close()
    }

    @Test
    fun `a paused pump resumes on the thread it already has`() {
        val sink = openSink()
        val pumpThread = AtomicReference<Thread>()
        val reads = AtomicInteger(0)
        val pumpRef = AtomicReference<PullPump>()
        val source = PcmSource { _, _, length ->
            pumpThread.compareAndSet(null, Thread.currentThread())
            // Paused from inside the first read, so the loop writes this one
            // chunk into a sink with room and then sleeps. Paused from the test
            // thread instead, the loop could fill the sink first and park in the
            // write, which is a different wait from the one being tested.
            if (reads.incrementAndGet() == 1) pumpRef.get().pause()
            length
        }

        PullPump(sink, source).use { pump ->
            pumpRef.set(pump)
            pump.start()
            awaitState(pumpThread, Thread.State.TIMED_WAITING)
            val before = reads.get()
            pump.start()
            awaitTrue { reads.get() > before }
            pump.isEnded shouldBe false
        }
        sink.close()
    }

    @Test
    fun `an interrupt while paused ends the pump, and start after it is harmless`() {
        val sink = openSink()
        val pumpThread = AtomicReference<Thread>()
        val pumpRef = AtomicReference<PullPump>()
        val source = PcmSource { _, _, length ->
            // Paused from inside the first read, for the reason the test above
            // gives: the loop then sleeps rather than parking in a full sink.
            if (pumpThread.compareAndSet(null, Thread.currentThread())) pumpRef.get().pause()
            length
        }

        PullPump(sink, source).use { pump ->
            pumpRef.set(pump)
            pump.start()
            // Parked in the idle sleep, which is where the interrupt used to kill
            // the thread and leave the pump claiming to be alive.
            awaitState(pumpThread, Thread.State.TIMED_WAITING)
            pumpThread.get().interrupt()

            awaitEnd(pump)
            (pump.failure is InterruptedException) shouldBe true
            pump.start()
            pump.isEnded shouldBe true
        }
        sink.close()
    }

    @Test
    fun `an interrupt during a parked write ends the pump`() {
        // The default fake holds 100 ms and nothing consumes it, so the write
        // parks on the device the way a full ring parks a real one.
        val sink = FakeAudioSink().also { it.open(format) }
        val pumpThread = AtomicReference<Thread>()
        val source = PcmSource { _, _, length ->
            pumpThread.compareAndSet(null, Thread.currentThread())
            length
        }

        PullPump(sink, source).use { pump ->
            pump.start()
            awaitTrue { pumpThread.get() != null }
            awaitState(pumpThread.get(), Thread.State.WAITING)
            pumpThread.get().interrupt()

            awaitEnd(pump)
            (pump.failure is InterruptedException) shouldBe true
            pump.start()
        }
        sink.close()
    }

    @Test
    fun `a write that fails ends the pump with its cause`() {
        val sink = FakeAudioSink().also { it.open(format) }
        val pumpThread = AtomicReference<Thread>()
        val source = PcmSource { _, _, length ->
            pumpThread.compareAndSet(null, Thread.currentThread())
            length
        }

        PullPump(sink, source).use { pump ->
            pump.start()
            awaitTrue { pumpThread.get() != null }
            awaitState(pumpThread.get(), Thread.State.WAITING)
            // A watchdog freeing a dead device: the write in flight throws.
            sink.close()

            awaitEnd(pump)
            (pump.failure is AudioException) shouldBe true
            pump.start()
            pump.isEnded shouldBe true
        }
    }

    @Test
    fun `a source that throws ends the pump with what it threw`() {
        val sink = openSink()
        val boom = IllegalStateException("decoder gave up")
        val source = PcmSource { _, _, _ -> throw boom }

        PullPump(sink, source).use { pump ->
            pump.start()
            awaitEnd(pump)
            pump.failure shouldBe boom
        }
        sink.close()
    }

    private fun awaitEnd(pump: PullPump) {
        awaitTrue { pump.isEnded }
    }

    private fun awaitState(thread: Thread, state: Thread.State) {
        awaitTrue { thread.state == state }
    }

    /** The same, for a thread that may not have been seen yet. */
    private fun awaitState(thread: AtomicReference<Thread>, state: Thread.State) {
        awaitTrue { thread.get()?.state == state }
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(1)
        condition() shouldBe true
    }

    @Test
    fun `a pump needs an open sink to size its period`() {
        val sink = FakeAudioSink()
        val failure = runCatching { PullPump(sink, PcmSource { _, _, _ -> 0 }) }.exceptionOrNull()
        (failure is IllegalArgumentException) shouldBe true
        sink.close()
    }
}
