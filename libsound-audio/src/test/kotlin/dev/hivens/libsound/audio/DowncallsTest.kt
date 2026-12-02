package dev.hivens.libsound.audio

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.management.ManagementFactory
import com.sun.management.ThreadMXBean as AllocatingThreadMXBean

/**
 * What calling a function found at runtime costs, counted.
 *
 * Against a real function out of the process's own libc, so nothing here needs
 * Windows or a graph: the mechanism is the same whichever table the address
 * came out of. Linking a handle per call was measured at 1363 bytes a call on
 * JDK 22, and what is held here is that nothing on these paths links again.
 */
class DowncallsTest {

    private val getpid: MemorySegment =
        Linker.nativeLinker().defaultLookup().find("getpid").orElseThrow()

    @Test
    fun `a shape is linked once however many equal descriptors ask for it`() {
        val first = Downcalls.shaped(FunctionDescriptor.of(ValueLayout.JAVA_INT))
        val linked = Downcalls.linkedShapes()
        repeat(1_000) {
            // A new descriptor each time, the way a call site that builds one
            // inline hands it over: equal, and not the same object.
            (Downcalls.shaped(FunctionDescriptor.of(ValueLayout.JAVA_INT)) === first) shouldBe true
        }
        Downcalls.linkedShapes() shouldBe linked
    }

    @Test
    fun `a shaped handle reaches the function it is given`() {
        val call = Downcalls.shaped(FunctionDescriptor.of(ValueLayout.JAVA_INT))
        (call.invokeExact(getpid) as Int).toLong() shouldBe ProcessHandle.current().pid()
        val bound = Downcalls.bound(getpid, FunctionDescriptor.of(ValueLayout.JAVA_INT))
        (bound.invokeExact() as Int).toLong() shouldBe ProcessHandle.current().pid()
    }

    @Test
    fun `calling through a kept handle allocates nothing`() {
        val counting = allocationCounter()
        val call = Downcalls.shaped(FunctionDescriptor.of(ValueLayout.JAVA_INT))
        var sink = 0
        val perCall = bytesPerCall(counting) { sink += call.invokeExact(getpid) as Int }
        withClue("$perCall bytes per call through a kept handle") { (perCall < KEPT_CEILING) shouldBe true }
        (sink != 0) shouldBe true
    }

    @Test
    fun `binding an address costs a fraction of linking for it`() {
        // The COM path: a fresh descriptor and a bind per call, which is what
        // every cold call site does now. Linking per call was 1363 bytes.
        val counting = allocationCounter()
        var sink = 0
        val perCall = bytesPerCall(counting) {
            sink += Downcalls.bound(getpid, FunctionDescriptor.of(ValueLayout.JAVA_INT)).invokeExact() as Int
        }
        withClue("$perCall bytes per bound call") { (perCall < BOUND_CEILING) shouldBe true }
        (sink != 0) shouldBe true
    }

    private fun allocationCounter(): AllocatingThreadMXBean {
        val threads = ManagementFactory.getThreadMXBean() as? AllocatingThreadMXBean
        Assumptions.assumeTrue(
            threads != null && threads.isThreadAllocatedMemorySupported,
            "this JVM does not count what a thread allocates",
        )
        return checkNotNull(threads).also { it.isThreadAllocatedMemoryEnabled = true }
    }

    private inline fun bytesPerCall(counting: AllocatingThreadMXBean, body: () -> Unit): Long {
        repeat(WARMUP) { body() }
        val before = counting.currentThreadAllocatedBytes
        repeat(MEASURED) { body() }
        return (counting.currentThreadAllocatedBytes - before) / MEASURED
    }

    private companion object {
        const val WARMUP = 20_000
        const val MEASURED = 20_000
        /** Measured at 0 on JDK 22. */
        const val KEPT_CEILING = 16L

        /**
         * Measured at 360 on JDK 22, most of it the descriptor the call site
         * builds. Linking per call was 1363, which is what this is set to catch.
         */
        const val BOUND_CEILING = 512L
    }
}
