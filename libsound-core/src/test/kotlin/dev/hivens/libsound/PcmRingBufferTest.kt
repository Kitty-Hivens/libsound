package dev.hivens.libsound

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PcmRingBufferTest {

    private val frame = 4

    private fun ring(frames: Int) = PcmRingBuffer(frames * frame, frame)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `what goes in comes out in order`() {
        val ring = ring(4)
        val src = ByteArray(8) { it.toByte() }
        ring.write(src, 0, 8) shouldBe 8
        val dst = ByteArray(8)
        ring.read(dst, 0, 8) shouldBe 8
        dst.toList() shouldBe src.toList()
    }

    @Test
    fun `a write that spans the end of the buffer wraps`() {
        val ring = ring(4)                       // 16 bytes
        ring.write(ByteArray(12) { 1 }, 0, 12)
        ring.read(ByteArray(12), 0, 12) shouldBe 12   // head is now at 12

        // 8 bytes from offset 12 has to split 4 + 4 around the end.
        val src = ByteArray(8) { (it + 100).toByte() }
        ring.write(src, 0, 8) shouldBe 8
        val dst = ByteArray(8)
        ring.read(dst, 0, 8) shouldBe 8
        dst.toList() shouldBe src.toList()
    }

    @Test
    fun `a full ring accepts what fits and counts the rest as overrun`() {
        val ring = ring(2)                       // 8 bytes
        ring.write(ByteArray(12), 0, 12) shouldBe 8
        ring.overruns shouldBe 4L
        ring.free() shouldBe 0
    }

    @Test
    fun `an empty ring hands back silence and counts the underrun`() {
        val ring = ring(4)
        ring.write(bytes(1, 2, 3, 4), 0, 4) shouldBe 4

        val dst = ByteArray(12) { 0x7F }
        // Real audio first, then zeros -- not a short return. A device callback
        // plays whatever it is handed, and leaving the tail as the caller's old
        // contents would replay a fragment.
        ring.read(dst, 0, 12) shouldBe 4
        dst.take(4) shouldBe listOf<Byte>(1, 2, 3, 4)
        dst.drop(4).all { it == 0.toByte() } shouldBe true
        ring.underruns shouldBe 8L
    }

    @Test
    fun `a partial accept is rounded down to a whole frame`() {
        val ring = ring(3)                       // 12 bytes
        ring.write(ByteArray(10), 0, 10) shouldBe 8   // 10 bytes is 2 frames plus 2
        ring.overruns shouldBe 2L
    }

    @Test
    fun `clear drops the contents`() {
        val ring = ring(4)
        ring.write(ByteArray(8), 0, 8)
        ring.available() shouldBe 8
        ring.clear()
        ring.available() shouldBe 0
    }

    @Test
    fun `writeFully parks until the consumer drains`() {
        val ring = ring(2)                       // 8 bytes
        val started = CountDownLatch(1)
        val done = AtomicBoolean(false)

        val writer = Thread({
            started.countDown()
            ring.writeFully(ByteArray(16), 0, 16)
            done.set(true)
        }, "ring-writer")
        writer.isDaemon = true
        writer.start()

        started.await(2, TimeUnit.SECONDS) shouldBe true
        Thread.sleep(150)
        // This is the pacing: the producer is held by the consumer's rate, not
        // by a timer, so it cannot run ahead of the device.
        done.get() shouldBe false

        ring.read(ByteArray(8), 0, 8)
        ring.read(ByteArray(8), 0, 8)
        writer.join(2_000)
        done.get() shouldBe true
    }

    @Test
    fun `writeFully gives up at its deadline`() {
        val ring = ring(2)
        val start = System.nanoTime()
        ring.writeFully(ByteArray(16), 0, 16, timeoutNanos = 150_000_000L) shouldBe false
        val elapsedMillis = (System.nanoTime() - start) / 1_000_000
        (elapsedMillis >= 100) shouldBe true
    }

    @Test
    fun `readFully parks until the device has captured the frames`() {
        // The capture direction's pacing, and the mirror of the test above. The
        // device writes and cannot wait. The consumer reads and must, because
        // the read returning is what tells a recorder that time has passed.
        val ring = ring(8)
        val started = CountDownLatch(1)
        val done = AtomicBoolean(false)

        val reader = Thread({
            started.countDown()
            ring.readFully(ByteArray(16), 0, 16)
            done.set(true)
        }, "ring-reader")
        reader.isDaemon = true
        reader.start()

        started.await(2, TimeUnit.SECONDS) shouldBe true
        Thread.sleep(150)
        done.get() shouldBe false

        // Half of what it asked for is still not enough, which is what
        // separates a blocking read from one that returns a count.
        ring.write(ByteArray(8), 0, 8)
        Thread.sleep(100)
        done.get() shouldBe false

        ring.write(ByteArray(8), 0, 8)
        reader.join(2_000)
        done.get() shouldBe true
    }

    @Test
    fun `readFully gives up at its deadline`() {
        val ring = ring(8)
        val start = System.nanoTime()
        ring.readFully(ByteArray(16), 0, 16, timeoutNanos = 150_000_000L) shouldBe false
        val elapsedMillis = (System.nanoTime() - start) / 1_000_000
        (elapsedMillis >= 100) shouldBe true
    }

    @Test
    fun `close releases a parked reader`() {
        // The same rule the writer has, one direction along: a read parked
        // against a device that has gone cannot free itself either.
        val ring = ring(8)
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = AtomicBoolean(true)

        val reader = Thread({
            started.countDown()
            result.set(ring.readFully(ByteArray(64), 0, 64))
            finished.countDown()
        }, "ring-reader")
        reader.isDaemon = true
        reader.start()

        started.await(2, TimeUnit.SECONDS) shouldBe true
        Thread.sleep(150)
        ring.close()

        finished.await(2, TimeUnit.SECONDS) shouldBe true
        result.get() shouldBe false
    }

    @Test
    fun `readFully hands back what was written, in order`() {
        val ring = ring(8)
        val written = ByteArray(16) { (it + 1).toByte() }
        ring.write(written, 0, 16) shouldBe 16
        val read = ByteArray(16)
        ring.readFully(read, 0, 16) shouldBe true
        read.toList() shouldBe written.toList()
    }

    @Test
    fun `close releases a parked writer`() {
        // The rule that makes AudioSink.close able to unblock a write: the
        // parked thread cannot free itself, so something else has to.
        val ring = ring(2)
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = AtomicBoolean(true)

        val writer = Thread({
            started.countDown()
            result.set(ring.writeFully(ByteArray(64), 0, 64))
            finished.countDown()
        }, "ring-writer")
        writer.isDaemon = true
        writer.start()

        started.await(2, TimeUnit.SECONDS) shouldBe true
        Thread.sleep(150)
        ring.close()

        finished.await(2, TimeUnit.SECONDS) shouldBe true
        result.get() shouldBe false
    }

    @Test
    fun `a closed ring accepts nothing further`() {
        val ring = ring(4)
        ring.close()
        ring.write(ByteArray(4), 0, 4) shouldBe 0
        ring.isClosed() shouldBe true
    }

    @Test
    fun `a finished ring takes nothing in and hands out what it holds`() {
        val ring = ring(8)
        val written = ByteArray(24) { (it + 1).toByte() }
        ring.write(written, 0, 24) shouldBe 24
        ring.finish()

        ring.write(written, 0, 4) shouldBe 0
        ring.writeFully(written, 0, 4) shouldBe false

        val read = ByteArray(24)
        ring.readFully(read, 0, 16) shouldBe true
        // More than is left, which is refused at once and takes nothing: what
        // is there still goes to a reader that asks for no more than that.
        ring.readFully(ByteArray(16), 0, 16) shouldBe false
        ring.readFully(read, 16, 8) shouldBe true
        read.toList() shouldBe written.toList()
        ring.readFully(read, 0, 4) shouldBe false
    }

    @Test
    fun `finish releases a parked reader, filled where what arrived is enough`() {
        listOf(16 to true, 8 to false).forEach { (arriving, filled) ->
            val ring = ring(8)
            val result = CompletableFuture<Boolean>()
            val reader = Thread({ result.complete(ring.readFully(ByteArray(24), 0, 24)) }, "ring-reader")
            reader.isDaemon = true
            ring.write(ByteArray(8), 0, 8)
            reader.start()
            while (reader.state != Thread.State.WAITING) Thread.sleep(5)

            // Nothing in between, so the reader wakes to a ring that has both
            // taken the last of the audio and been finished.
            ring.write(ByteArray(arriving), 0, arriving)
            ring.finish()
            result.get(2, TimeUnit.SECONDS) shouldBe filled
        }
    }

    @Test
    fun `close refuses a reader whatever the ring still holds`() {
        val ring = ring(4)
        ring.write(ByteArray(16), 0, 16)
        ring.finish()
        ring.close()
        ring.readFully(ByteArray(4), 0, 4) shouldBe false
    }

    @Test
    fun `a capacity that is not whole frames is refused`() {
        assertThrows<IllegalArgumentException> { PcmRingBuffer(10, 4) }
        assertThrows<IllegalArgumentException> { PcmRingBuffer(0, 4) }
        assertThrows<IllegalArgumentException> { PcmRingBuffer(16, 0) }
    }

    @Test
    fun `a read of a partial frame is refused`() {
        val ring = ring(4)
        assertThrows<IllegalArgumentException> { ring.read(ByteArray(8), 0, 5) }
    }

    @Test
    fun `a range outside the array is refused`() {
        val ring = ring(4)
        assertThrows<IllegalArgumentException> { ring.write(ByteArray(4), 0, 8) }
        assertThrows<IllegalArgumentException> { ring.write(ByteArray(4), -1, 4) }
    }
}
