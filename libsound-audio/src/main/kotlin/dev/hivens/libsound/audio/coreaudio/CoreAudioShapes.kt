package dev.hivens.libsound.audio.coreaudio

import dev.hivens.libsound.audio.UpcallTarget
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.ValueLayout

/**
 * The two methods CoreAudio is given a pointer to, declared once.
 *
 * Both are resolved reflectively when a native image builds, and an image
 * refuses a method its metadata does not name: the first would be an output
 * unit that starts and is never asked for audio, the second a backend that
 * never hears a device appear. Declared here so the module's metadata carries
 * them whatever machine rendered it, which for this backend is every machine
 * but a Mac.
 */
internal object CoreAudioShapes {

    /**
     * `AURenderCallback(ref, flags, timestamp, bus, frames, buffers)`, which
     * the unit's own thread calls for every cycle.
     */
    private val RENDER: FunctionDescriptor = FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
    )

    /** `AudioObjectPropertyListenerProc(object, count, addresses, data)`. */
    private val PROPERTY_LISTENER: FunctionDescriptor = FunctionDescriptor.of(
        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS, ValueLayout.ADDRESS,
    )

    val RENDER_CALLBACK: UpcallTarget = UpcallTarget(CoreAudioSink::class.java, "onRender", RENDER)

    val PROPERTY_CHANGED: UpcallTarget =
        UpcallTarget(CoreAudioBackend::class.java, "onPropertyChanged", PROPERTY_LISTENER)

    /** Both, for the module's declared surface. */
    val UPCALLS: List<UpcallTarget> = listOf(RENDER_CALLBACK, PROPERTY_CHANGED)
}
