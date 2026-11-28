package dev.hivens.libsound.audio

import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.util.concurrent.ConcurrentHashMap

/**
 * Downcall handles for functions found at runtime, linked once per shape.
 *
 * A method on a PipeWire proxy and a method on a COM interface are both a
 * pointer read out of a table, so the address is not known until the call. The
 * obvious way to call one is to link a handle for that address there and then,
 * and that is what every such call here used to do. It cost 1363 bytes per call
 * on JDK 22, measured, even though the JDK keeps the native stub for a shape it
 * has linked before: what it does not keep is everything around the stub.
 *
 * Linked without an address instead, a handle takes the target as its first
 * argument, so one handle serves every function of that shape on every object,
 * and calling through it allocates nothing.
 */
internal object Downcalls {

    private val linker = Linker.nativeLinker()

    /** One linked shape, and the handles already fixed to an address through it. */
    private class Shape(val handle: MethodHandle) {
        val bound = ConcurrentHashMap<Long, MethodHandle>()
    }

    private val linked = ConcurrentHashMap<FunctionDescriptor, Shape>()

    private fun shapeOf(shape: FunctionDescriptor): Shape =
        linked[shape] ?: linked.computeIfAbsent(shape) { Shape(linker.downcallHandle(it)) }

    /**
     * A handle for [shape] that takes the function's address as its first
     * argument, linked the first time the shape is asked for and kept.
     *
     * What a hot path holds in a constant and calls with the address it has
     * just read.
     */
    fun shaped(shape: FunctionDescriptor): MethodHandle = shapeOf(shape).handle

    /**
     * A handle for [shape] fixed to [target], for a caller whose signature
     * already has the address folded in.
     *
     * Kept by address as well as by shape. A method's address in a vtable is
     * where its code is, which every instance of the interface shares for as
     * long as the library implementing it is loaded, so the set stays as small
     * as the number of distinct methods called. Measured on JDK 22, a call
     * through here costs 360 bytes against 1363 for linking, and most of what
     * is left is the descriptor a call site builds inline. A path that wants
     * zero keeps the bound handle itself, as the WASAPI sink does for its write
     * loop.
     */
    fun bound(target: MemorySegment, shape: FunctionDescriptor): MethodHandle {
        val kept = shapeOf(shape)
        val address = target.address()
        return kept.bound[address] ?: kept.bound.computeIfAbsent(address) {
            MethodHandles.insertArguments(kept.handle, 0, MemorySegment.ofAddress(it))
        }
    }

    /** How many shapes have been linked, which a test holds constant across calls. */
    fun linkedShapes(): Int = linked.size
}
