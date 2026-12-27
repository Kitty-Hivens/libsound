package dev.hivens.libsound.audio.wasapi

import dev.hivens.libsound.audio.UpcallTarget
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.ValueLayout

/**
 * Every shape this backend links a COM call at, and every method it lets the
 * audio service call back into.
 *
 * A COM method is an address read out of a vtable at the moment of the call,
 * and the notification interfaces are vtables of ours filled with pointers
 * into Kotlin. Neither is anything a native image's analysis can follow, so
 * both halves are registered from the shipped metadata, and both are declared
 * here so that metadata can be rendered from the code on a machine with no
 * Windows in sight.
 *
 * Named for their arguments, with a method that takes each, because that is
 * what a vtable slot has: the slot index says which method, and the shape says
 * how to call it.
 */
internal object WasapiShapes {

    private val ADDR = ValueLayout.ADDRESS
    private val I32 = ValueLayout.JAVA_INT
    private val I64 = ValueLayout.JAVA_LONG
    private val F32 = ValueLayout.JAVA_FLOAT

    /** `HRESULT f(this)`: AddRef, Release, Start, Stop. */
    val SELF: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR)

    /** `HRESULT f(this, out)`: GetCount, GetId, GetState, the readers. */
    val OUT: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, ADDR)

    /** `HRESULT f(this, in, out)`: QueryInterface, GetValue, OnPropertyValueChanged. */
    val IN_OUT: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, ADDR, ADDR)

    /** `HRESULT f(this, int, pointer)`: Item, OpenPropertyStore, SetMute with its context, SetAllVolumes. */
    val INT_OUT: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, I32, ADDR)

    /** `HRESULT f(this, int, int, out)`: EnumAudioEndpoints, GetDefaultAudioEndpoint. */
    val TWO_INTS_OUT: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, I32, I32, ADDR)

    /** `HRESULT f(this, in, int)`: OnDeviceStateChanged. */
    val IN_INT: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, ADDR, I32)

    /** `HRESULT f(this, int)`: OnSessionStateChanged, OnSessionDisconnected. */
    val INT: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, I32)

    /** `HRESULT IAudioRenderClient::ReleaseBuffer(this, frames, flags)`. */
    val TWO_INTS: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, I32, I32)

    /** `HRESULT IMMDevice::Activate(this, iid, clsctx, params, out)`. */
    val ACTIVATE: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, ADDR, I32, ADDR, ADDR)

    /** `HRESULT ISimpleAudioVolume::SetMasterVolume(this, level, context)`. */
    val FLOAT_CONTEXT: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, F32, ADDR)

    /** `HRESULT IAudioSessionEvents::OnSimpleVolumeChanged(this, level, muted, context)`. */
    val VOLUME_EVENT: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, F32, I32, ADDR)

    /** `HRESULT IAudioSessionEvents::OnChannelVolumeChanged(this, count, levels, changed, context)`. */
    val CHANNEL_VOLUME_EVENT: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, I32, ADDR, I32, ADDR)

    /** `HRESULT IAudioClient::Initialize(this, mode, flags, duration, period, format, session)`. */
    val CLIENT_INITIALIZE: FunctionDescriptor =
        FunctionDescriptor.of(I32, ADDR, I32, I32, I64, I64, ADDR, ADDR)

    /** `HRESULT IAudioRenderClient::GetBuffer(this, frames, out)`. */
    val GET_BUFFER: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, I32, ADDR)

    /** `HRESULT IAudioClock::GetPosition(this, position, qpc)`, both written out. */
    val GET_POSITION: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, ADDR, ADDR)


    // -- the two calls that are not COM at all ---------------------------------

    /** `HANDLE OpenProcess(access, inherit, pid)`, for the name behind a session. */
    val OPEN_PROCESS: FunctionDescriptor = FunctionDescriptor.of(ADDR, I32, I32, I32)

    /** `BOOL QueryFullProcessImageNameW(process, flags, buffer, size)`. */
    val PROCESS_IMAGE_NAME: FunctionDescriptor = FunctionDescriptor.of(I32, ADDR, I32, ADDR, ADDR)

    /** Every shape above, for the module's declared surface. */
    val DOWNCALLS: List<FunctionDescriptor> = listOf(
        SELF, OUT, IN_OUT, INT_OUT, TWO_INTS_OUT, IN_INT, INT, TWO_INTS, ACTIVATE, FLOAT_CONTEXT,
        VOLUME_EVENT, CHANNEL_VOLUME_EVENT, CLIENT_INITIALIZE, GET_BUFFER, GET_POSITION,
        OPEN_PROCESS, PROCESS_IMAGE_NAME,
    )

    // -- the vtables this backend implements -----------------------------------

    /** `IMMNotificationClient`, which the enumerator calls when devices come and go. */
    val DEVICE_NOTIFICATIONS: List<UpcallTarget> = listOf(
        UpcallTarget(WasapiBackend::class.java, "onQueryInterface", IN_OUT),
        UpcallTarget(WasapiBackend::class.java, "onAddRef", SELF),
        UpcallTarget(WasapiBackend::class.java, "onRelease", SELF),
        UpcallTarget(WasapiBackend::class.java, "onDeviceStateChanged", IN_INT),
        UpcallTarget(WasapiBackend::class.java, "onDeviceAdded", OUT),
        UpcallTarget(WasapiBackend::class.java, "onDeviceRemoved", OUT),
        UpcallTarget(WasapiBackend::class.java, "onDefaultDeviceChanged", TWO_INTS_OUT),
        UpcallTarget(WasapiBackend::class.java, "onPropertyValueChanged", IN_OUT),
    )

    /** `IAudioSessionEvents`, which the service calls for one session's changes. */
    val SESSION_EVENTS: List<UpcallTarget> = listOf(
        UpcallTarget(WasapiMixer::class.java, "onQueryInterface", IN_OUT),
        UpcallTarget(WasapiMixer::class.java, "onAddRef", SELF),
        UpcallTarget(WasapiMixer::class.java, "onRelease", SELF),
        UpcallTarget(WasapiMixer::class.java, "onDisplayNameChanged", IN_OUT),
        UpcallTarget(WasapiMixer::class.java, "onIconPathChanged", IN_OUT),
        UpcallTarget(WasapiMixer::class.java, "onSimpleVolumeChanged", VOLUME_EVENT),
        UpcallTarget(WasapiMixer::class.java, "onChannelVolumeChanged", CHANNEL_VOLUME_EVENT),
        UpcallTarget(WasapiMixer::class.java, "onGroupingParamChanged", IN_OUT),
        UpcallTarget(WasapiMixer::class.java, "onStateChanged", INT),
        UpcallTarget(WasapiMixer::class.java, "onSessionDisconnected", INT),
    )

    /** The same interface again, for a sink listening to its own session. */
    val SINK_SESSION_EVENTS: List<UpcallTarget> = listOf(
        UpcallTarget(WasapiSessionListener::class.java, "onQueryInterface", IN_OUT),
        UpcallTarget(WasapiSessionListener::class.java, "onAddRef", SELF),
        UpcallTarget(WasapiSessionListener::class.java, "onRelease", SELF),
        UpcallTarget(WasapiSessionListener::class.java, "onDisplayNameChanged", IN_OUT),
        UpcallTarget(WasapiSessionListener::class.java, "onIconPathChanged", IN_OUT),
        UpcallTarget(WasapiSessionListener::class.java, "onSimpleVolumeChanged", VOLUME_EVENT),
        UpcallTarget(WasapiSessionListener::class.java, "onChannelVolumeChanged", CHANNEL_VOLUME_EVENT),
        UpcallTarget(WasapiSessionListener::class.java, "onGroupingParamChanged", IN_OUT),
        UpcallTarget(WasapiSessionListener::class.java, "onStateChanged", INT),
        UpcallTarget(WasapiSessionListener::class.java, "onSessionDisconnected", INT),
    )

    /** `IAudioSessionNotification`, the one call that says a session appeared. */
    val SESSION_NOTIFICATION: List<UpcallTarget> = listOf(
        UpcallTarget(WasapiMixer::class.java, "onSessionCreated", OUT),
    )

    /** All four, for the module's declared surface. */
    val UPCALLS: List<UpcallTarget> =
        DEVICE_NOTIFICATIONS + SESSION_EVENTS + SINK_SESSION_EVENTS + SESSION_NOTIFICATION
}
