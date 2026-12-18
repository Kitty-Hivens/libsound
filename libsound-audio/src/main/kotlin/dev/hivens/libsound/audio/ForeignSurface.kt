package dev.hivens.libsound.audio

import dev.hivens.libsound.audio.coreaudio.CoreAudioLibrary
import dev.hivens.libsound.audio.coreaudio.CoreAudioShapes
import dev.hivens.libsound.audio.pipewire.PipeWireLibrary
import dev.hivens.libsound.audio.pipewire.PipeWireRegistry
import dev.hivens.libsound.audio.pipewire.PipeWireShapes
import dev.hivens.libsound.audio.pulse.PulseLibrary
import dev.hivens.libsound.audio.pulse.PulseShapes
import dev.hivens.libsound.audio.realtime.RealtimeThreads
import dev.hivens.libsound.audio.wasapi.WasapiCom
import dev.hivens.libsound.audio.wasapi.WasapiShapes
import java.lang.foreign.FunctionDescriptor

/**
 * Every native call this module makes, as the code declares them.
 *
 * The jar ships reachability metadata because a native image resolves only
 * what is registered at build time, and nothing here can be inferred from the
 * code by an image's analysis: a library symbol is bound from a descriptor
 * built at runtime, a proxy or vtable method is an address read at the moment
 * of the call, and an upcall target is found by name. A shape or a method the
 * file is missing is a call that aborts in a consumer's binary on a path that
 * works perfectly on the JVM.
 *
 * `NativeImageMetadataTest` renders the shipped file from these lists and
 * fails when the two disagree, so a backend that grows a call is a red build
 * rather than somebody else's broken image.
 *
 * Declared rather than recorded while running, which is the whole point for
 * this module: its four backends cannot be reached from one machine, and a
 * tracing agent holds only what the machine that ran it touched. These lists
 * render the same file on any of them.
 */
internal object ForeignSurface {

    /** Every shape a handle is linked at, except the one variadic call below. */
    val DOWNCALLS: List<FunctionDescriptor> =
        PulseLibrary.DOWNCALL_DESCRIPTORS +
            PipeWireLibrary.DOWNCALL_DESCRIPTORS +
            PipeWireRegistry.PROXY_SHAPES +
            CoreAudioLibrary.DOWNCALL_DESCRIPTORS +
            WasapiCom.DOWNCALL_DESCRIPTORS +
            WasapiShapes.DOWNCALLS +
            RealtimeThreads.DESCRIPTORS.values

    /**
     * The one call linked as variadic, with the argument its variadic part
     * starts at. A native image registers it with the same option, which is
     * why it cannot sit in the list above.
     */
    val VARIADIC_DOWNCALLS: List<Pair<FunctionDescriptor, Int>> =
        listOf(PipeWireLibrary.SET_CONTROL_SHAPE to PipeWireLibrary.VARIADIC_FROM)

    /** Every method a sound server or the platform is given a pointer to. */
    val UPCALLS: List<UpcallTarget> =
        PulseShapes.UPCALLS + PipeWireShapes.UPCALLS + WasapiShapes.UPCALLS + CoreAudioShapes.UPCALLS
}
