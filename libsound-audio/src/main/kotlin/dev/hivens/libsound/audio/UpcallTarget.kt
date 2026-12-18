package dev.hivens.libsound.audio

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.invoke.MethodHandles

/**
 * One method this module hands the platform a pointer to.
 *
 * Declared rather than written out at the call site, and it does the building
 * itself, so the shape, the method and the stub cannot drift apart: a native
 * image resolves the lookup below reflectively and refuses a method the shipped
 * metadata does not name, which is a failure a consumer meets and no suite
 * here would.
 */
internal class UpcallTarget(
    val owner: Class<*>,
    val method: String,
    val descriptor: FunctionDescriptor,
) {
    /**
     * A stub for [receiver], alive for as long as [arena].
     *
     * The method is looked up by name on [owner], so it must be public: Kotlin
     * mangles an internal one and the lookup sees what is written.
     */
    fun stub(receiver: Any, arena: Arena): MemorySegment = Linker.nativeLinker().upcallStub(
        MethodHandles.lookup()
            .findVirtual(owner, method, descriptor.toMethodType())
            .bindTo(receiver),
        descriptor,
        arena,
    )
}
