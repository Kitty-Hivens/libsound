package dev.hivens.libsound.audio.pulse

import dev.hivens.libsound.audio.UpcallTarget
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.ValueLayout

/**
 * Every callback this backend hands libpulse, declared once.
 *
 * libpulse answers a request by calling back, so each of these is a pointer
 * into Kotlin that the mainloop thread invokes. A native image resolves the
 * method behind one reflectively and refuses a method its metadata does not
 * name, which would be a backend that connects, asks for a device list and
 * never hears an answer.
 *
 * Declared here rather than at each `upcallStub` call for two reasons. The
 * module's metadata is rendered from this list on a machine that need not have
 * libpulse at all, and a shape written beside the lookup is a shape that can
 * disagree with it: `pa_sink_info_cb_t` takes four arguments and the method
 * that answers it must take four, which is now one line to read instead of
 * two places to compare.
 */
internal object PulseShapes {

    private val ADDR = ValueLayout.ADDRESS
    private val I32 = ValueLayout.JAVA_INT
    private val I64 = ValueLayout.JAVA_LONG

    /** `pa_sink_info_cb_t` and its siblings: context, the info, end-of-list, user data. */
    private val INFO_LIST: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, ADDR, I32, ADDR)

    /** `pa_server_info_cb_t`, which has no end-of-list because there is one server. */
    private val SERVER_INFO: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, ADDR, ADDR)

    /** `pa_context_success_cb_t`: context, whether it worked, user data. */
    private val SUCCESS: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, ADDR)

    /** `pa_context_index_cb_t`, the index a module load produced. */
    private val INDEX: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, ADDR)

    /** `pa_context_subscribe_cb_t`: context, the event, the index it names, user data. */
    private val SUBSCRIPTION: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I32, I32, ADDR)

    /** `pa_context_notify_cb_t`, for a state change with nothing else to say. */
    private val NOTIFY: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, ADDR)

    /** `pa_stream_request_cb_t`, the bytes the server is ready to take or hand over. */
    private val STREAM_REQUEST: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDR, I64, ADDR)

    // -- the backend's own ----------------------------------------------------

    val SINK_INFO: UpcallTarget = target(PulseBackend::class.java, "onSinkInfo", INFO_LIST)
    val SOURCE_INFO: UpcallTarget = target(PulseBackend::class.java, "onSourceInfo", INFO_LIST)
    val SERVER: UpcallTarget = target(PulseBackend::class.java, "onServerInfo", SERVER_INFO)
    val MODULE_INFO: UpcallTarget = target(PulseBackend::class.java, "onModuleInfo", INFO_LIST)
    val CONTROL_SUCCESS: UpcallTarget = target(PulseBackend::class.java, "onControlSuccess", SUCCESS)
    val SINK_INPUT: UpcallTarget = target(PulseBackend::class.java, "onSinkInput", INFO_LIST)
    val MONITOR_SINK: UpcallTarget = target(PulseBackend::class.java, "onMonitorSink", INFO_LIST)
    val SAMPLE_INFO: UpcallTarget = target(PulseBackend::class.java, "onSampleInfo", INFO_LIST)
    val SUBSCRIBE: UpcallTarget = target(PulseBackend::class.java, "onSubscribe", SUBSCRIPTION)

    // -- the mixer's ----------------------------------------------------------

    val MIXER_SINK: UpcallTarget = target(PulseMixer::class.java, "onSink", INFO_LIST)
    val MIXER_SOURCE: UpcallTarget = target(PulseMixer::class.java, "onSource", INFO_LIST)
    val MIXER_SINK_INPUT: UpcallTarget = target(PulseMixer::class.java, "onSinkInput", INFO_LIST)
    val MIXER_SOURCE_OUTPUT: UpcallTarget = target(PulseMixer::class.java, "onSourceOutput", INFO_LIST)
    val MIXER_CARD: UpcallTarget = target(PulseMixer::class.java, "onCard", INFO_LIST)
    val MIXER_SUBSCRIBE: UpcallTarget = target(PulseMixer::class.java, "onSubscribe", SUBSCRIPTION)
    val MIXER_MONITOR_SINK: UpcallTarget = target(PulseMixer::class.java, "onMonitorSink", INFO_LIST)
    val MIXER_CONTROL_SUCCESS: UpcallTarget = target(PulseMixer::class.java, "onControlSuccess", SUCCESS)
    val MIXER_MODULE_INDEX: UpcallTarget = target(PulseMixer::class.java, "onModuleIndex", INDEX)

    // -- the stream's ---------------------------------------------------------

    val CONTEXT_NOTIFY: UpcallTarget = target(PulseContext::class.java, "onNotify", NOTIFY)
    val CONTEXT_DATA_REQUEST: UpcallTarget = target(PulseContext::class.java, "onDataRequest", STREAM_REQUEST)
    val SINK_UNDERFLOW: UpcallTarget = target(PulseSink::class.java, "onUnderflow", NOTIFY)
    val SINK_OVERFLOW: UpcallTarget = target(PulseSink::class.java, "onOverflow", NOTIFY)
    val METER_READ: UpcallTarget = target(PulseMeter::class.java, "onRead", STREAM_REQUEST)

    // -- a volume group's -----------------------------------------------------

    val SLIDER_SINK_INPUT: UpcallTarget = target(PulseSlider::class.java, "onSinkInput", INFO_LIST)
    val SLIDER_CONTROL_SET: UpcallTarget = target(PulseSlider::class.java, "onControlSet", SUCCESS)

    /** Every one of them, for the module's declared surface. */
    val UPCALLS: List<UpcallTarget> = listOf(
        SINK_INFO, SOURCE_INFO, SERVER, MODULE_INFO, CONTROL_SUCCESS, SINK_INPUT, MONITOR_SINK, SAMPLE_INFO,
        SUBSCRIBE,
        MIXER_SINK, MIXER_SOURCE, MIXER_SINK_INPUT, MIXER_SOURCE_OUTPUT, MIXER_CARD, MIXER_SUBSCRIBE,
        MIXER_MONITOR_SINK, MIXER_CONTROL_SUCCESS, MIXER_MODULE_INDEX,
        CONTEXT_NOTIFY, CONTEXT_DATA_REQUEST, SINK_UNDERFLOW, SINK_OVERFLOW, METER_READ,
        SLIDER_SINK_INPUT, SLIDER_CONTROL_SET,
    )

    private fun target(owner: Class<*>, method: String, descriptor: FunctionDescriptor): UpcallTarget =
        UpcallTarget(owner, method, descriptor)
}
