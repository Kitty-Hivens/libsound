package dev.hivens.libsound.audio.pipewire

import dev.hivens.libsound.audio.UpcallTarget
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.ValueLayout

/**
 * Every call shape this backend links, declared once.
 *
 * Two kinds, and the graph needs both. A method on a proxy is a pointer read
 * out of a table, so each call links a handle from one of the descriptors
 * below rather than from anything an image's analysis can follow. And the
 * graph answers through events, which are pointers into Kotlin: the method
 * behind one is resolved reflectively, and an image refuses a method its
 * metadata does not name, which would be a stream that connects and is never
 * asked for audio.
 *
 * Declared here rather than beside each call so that the module's metadata can
 * be rendered from a list, and so that a shape and the method that answers it
 * are one line apart instead of two places to compare.
 */
internal object PipeWireShapes {

    private val ADDR = ValueLayout.ADDRESS
    private val I32 = ValueLayout.JAVA_INT

    // -- the events a stream is given -----------------------------------------

    /** `process`, which is the graph asking for or handing over a cycle's audio. */
    private val PROCESS: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR)

    /** `state_changed`: data, the old state, the new one, the error if any. */
    private val STATE_CHANGED: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, I32, ADDR)

    /** `param_changed`: data, which parameter, the POD it now is. */
    private val PARAM_CHANGED: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, ADDR)

    /** `control_info`: data, which control, the control with the values it now has. */
    private val CONTROL_INFO: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, ADDR)

    // -- the events the registry and its proxies are given ---------------------

    /** `global`: data, id, permissions, type, version, properties. */
    private val GLOBAL: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, I32, ADDR, I32, ADDR)

    /** `global_remove`: data and the id that has gone. */
    private val GLOBAL_REMOVE: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32)

    /** `done`: data, the id that was synced, the sequence number. */
    private val CORE_DONE: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, I32)

    /** `error`: data, the id, its sequence, the result, the message. */
    private val CORE_ERROR: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, I32, I32, ADDR)

    /** A metadata property, which answers whether it was taken. */
    private val METADATA_PROPERTY: FunctionDescriptor =
        FunctionDescriptor.of(I32, ADDR, I32, ADDR, ADDR, ADDR)

    /** `info` on a node or a device: data and the info struct. */
    private val INFO: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, ADDR)

    /** `param`: data, the sequence, the id, the index, the next index, the POD. */
    private val PARAM: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, I32, I32, I32, ADDR)

    /** A proxy going away, which is how a created object reports its own end. */
    private val PROXY_DESTROY: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR)

    val SINK_PROCESS: UpcallTarget = UpcallTarget(PipeWireSink::class.java, "onProcess", PROCESS)
    val SINK_STATE_CHANGED: UpcallTarget = UpcallTarget(PipeWireSink::class.java, "onStateChanged", STATE_CHANGED)
    val SINK_PARAM_CHANGED: UpcallTarget = UpcallTarget(PipeWireSink::class.java, "onParamChanged", PARAM_CHANGED)

    val SINK_CONTROL_INFO: UpcallTarget = UpcallTarget(PipeWireSink::class.java, "onControlInfo", CONTROL_INFO)
    val SINK_CORE_DONE: UpcallTarget = UpcallTarget(PipeWireSink::class.java, "onCoreDone", CORE_DONE)

    val SOURCE_PROCESS: UpcallTarget = UpcallTarget(PipeWireSource::class.java, "onProcess", PROCESS)
    val SOURCE_STATE_CHANGED: UpcallTarget =
        UpcallTarget(PipeWireSource::class.java, "onStateChanged", STATE_CHANGED)
    val SOURCE_PARAM_CHANGED: UpcallTarget =
        UpcallTarget(PipeWireSource::class.java, "onParamChanged", PARAM_CHANGED)

    val REGISTRY_GLOBAL: UpcallTarget = UpcallTarget(PipeWireRegistry::class.java, "onGlobal", GLOBAL)
    val REGISTRY_GLOBAL_REMOVE: UpcallTarget =
        UpcallTarget(PipeWireRegistry::class.java, "onGlobalRemove", GLOBAL_REMOVE)
    val CORE_DONE_EVENT: UpcallTarget = UpcallTarget(PipeWireRegistry::class.java, "onCoreDone", CORE_DONE)
    val CORE_ERROR_EVENT: UpcallTarget = UpcallTarget(PipeWireRegistry::class.java, "onCoreError", CORE_ERROR)
    val METADATA_PROPERTY_EVENT: UpcallTarget =
        UpcallTarget(PipeWireRegistry::class.java, "onMetadataProperty", METADATA_PROPERTY)
    val NODE_INFO: UpcallTarget = UpcallTarget(PipeWireRegistry::class.java, "onNodeInfo", INFO)
    val NODE_PARAM: UpcallTarget = UpcallTarget(PipeWireRegistry::class.java, "onNodeParam", PARAM)
    val DEVICE_PROFILE: UpcallTarget = UpcallTarget(PipeWireRegistry::class.java, "onProfile", INFO)
    val MODULE_DESTROY: UpcallTarget =
        UpcallTarget(PipeWireRegistry::class.java, "onModuleDestroy", PROXY_DESTROY)

    /** Every event this backend answers, for the module's declared surface. */
    val UPCALLS: List<UpcallTarget> = listOf(
        SINK_PROCESS, SINK_STATE_CHANGED, SINK_PARAM_CHANGED, SINK_CONTROL_INFO, SINK_CORE_DONE,
        SOURCE_PROCESS, SOURCE_STATE_CHANGED, SOURCE_PARAM_CHANGED,
        REGISTRY_GLOBAL, REGISTRY_GLOBAL_REMOVE, CORE_DONE_EVENT, CORE_ERROR_EVENT, METADATA_PROPERTY_EVENT,
        NODE_INFO, NODE_PARAM, DEVICE_PROFILE, MODULE_DESTROY,
    )
}
