package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.DeviceId

/**
 * What a libpulse capture case records from, in place of the default input.
 *
 * The default input on a developer's machine is a microphone in a room, and a
 * suite that opened it every run would record a room nobody agreed to have
 * recorded. A sink's monitor exercises the same `pa_stream_connect_record`
 * against a named source, and carries only what the machine is playing.
 * `LIBSOUND_CAPTURE_DEVICE` names a source to use instead, for a run that means
 * to exercise a real input.
 *
 * Null only where the server lists no monitor, which a server with any output
 * does not do. A config given that null records the default input after all, so
 * a case that cannot accept that refuses rather than passing it on.
 */
internal fun captureDeviceWithoutAMicrophone(backend: AudioBackend): DeviceId? {
    System.getenv("LIBSOUND_CAPTURE_DEVICE")?.takeIf { it.isNotBlank() }?.let { return DeviceId(it) }
    return backend.captureDevices().firstOrNull { it.isMonitor }?.id
}
