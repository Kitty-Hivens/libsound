package dev.hivens.libsound.session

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

/**
 * Every native call this module makes, as the code declares them.
 *
 * The jars ship reachability metadata because a native image resolves only what
 * is registered at build time, and every call here is linked from a descriptor
 * built at runtime, which an image's analysis cannot follow. `NativeImageMetadataTest`
 * renders the shipped file from these lists and fails when the two disagree, so
 * a shape added without a regenerated file is a red build rather than somebody
 * else's broken binary.
 *
 * Declared rather than recorded while running, and that is the point: this
 * module's Windows and macOS calls cannot be reached from one machine, and a
 * recording holds only what the machine that ran it touched. These lists render
 * the same file anywhere.
 */
internal object ForeignSurface {

    /** Every downcall shape, on every platform this module speaks to. */
    val DOWNCALLS: List<FunctionDescriptor> =
        dev.hivens.libsound.session.macos.Objc.DOWNCALL_DESCRIPTORS +
            dev.hivens.libsound.session.smtc.WinRt.DOWNCALL_DESCRIPTORS +
            dev.hivens.libsound.session.smtc.SmtcAbi.CALL_SHAPES

    /** Every method the platform is given a pointer to. */
    val UPCALLS: List<UpcallTarget> =
        dev.hivens.libsound.session.smtc.SmtcSession.UPCALL_TARGETS +
            dev.hivens.libsound.session.macos.MpNowPlayingSession.UPCALL_TARGETS
}
