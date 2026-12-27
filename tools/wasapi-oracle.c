/*
 * Slot and GUID oracle for the WASAPI subset libsound binds.
 *
 * Not part of the build. Cross-compile it against the real Windows headers and
 * run it (wine is enough), then transcribe its output into the Kotlin ABI table.
 *
 *   x86_64-w64-mingw32-gcc -o wasapi-oracle.exe wasapi-oracle.c -lole32 -luuid
 *   wine wasapi-oracle.exe
 *
 * Why an oracle for COM specifically. A vtable slot index is decided by the
 * order methods are declared in the interface, and nothing at runtime checks
 * it: calling slot 4 when you meant slot 5 invokes a different function with a
 * different signature, which is a crash if you are lucky and silent corruption
 * if you are not. The numbers below are printed from the headers that define
 * them rather than read off documentation, for the same reason the libpulse
 * offsets are.
 */

#define INITGUID
#define COBJMACROS
#define WIN32_LEAN_AND_MEAN

#include <initguid.h>
#include <windows.h>
#include <mmreg.h>
#include <ksmedia.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <audiopolicy.h>
#include <endpointvolume.h>
#include <functiondiscoverykeys_devpkey.h>
#include <stddef.h>
#include <stdio.h>

#define SECTION(name) printf("\n== %s ==\n", name)

/* A vtable is an array of function pointers, and the slot index is the offset in
 * pointer-sized units. */
#define SLOT(vt, m) \
    printf("  %-52s = %2llu\n", #m, (unsigned long long)(offsetof(vt, m) / sizeof(void *)))

#define VALUE(expr) \
    printf("  %-52s = %lld\n", #expr, (long long)(expr))

#define HEX(expr) \
    printf("  %-52s = 0x%08llX\n", #expr, (unsigned long long)(unsigned int)(expr))

#define OFFSET(t, m) \
    printf("  %-52s = %llu\n", #t "." #m, (unsigned long long)offsetof(t, m))

#define SIZE(t) \
    printf("  %-52s = %llu\n", "sizeof(" #t ")", (unsigned long long)sizeof(t))

static void print_guid(const char *name, const GUID *g) {
    printf("  %-52s = %08lX-%04X-%04X-%02X%02X-%02X%02X%02X%02X%02X%02X\n",
           name,
           (unsigned long)g->Data1, g->Data2, g->Data3,
           g->Data4[0], g->Data4[1], g->Data4[2], g->Data4[3],
           g->Data4[4], g->Data4[5], g->Data4[6], g->Data4[7]);
}

#define GUID_OF(g) print_guid(#g, &g)

int main(void) {
    printf("WASAPI oracle -- mingw-w64 headers, x86_64\n");
    printf("pointer size = %llu\n", (unsigned long long)sizeof(void *));

    /* Every COM interface starts with IUnknown's three slots, so 0/1/2 are
     * always QueryInterface/AddRef/Release. Printed once to prove it. */
    SECTION("IUnknown (the first three slots of everything)");
    SLOT(IUnknownVtbl, QueryInterface);
    SLOT(IUnknownVtbl, AddRef);
    SLOT(IUnknownVtbl, Release);

    SECTION("IMMDeviceEnumerator");
    SLOT(IMMDeviceEnumeratorVtbl, EnumAudioEndpoints);
    SLOT(IMMDeviceEnumeratorVtbl, GetDefaultAudioEndpoint);
    SLOT(IMMDeviceEnumeratorVtbl, GetDevice);
    SLOT(IMMDeviceEnumeratorVtbl, RegisterEndpointNotificationCallback);
    SLOT(IMMDeviceEnumeratorVtbl, UnregisterEndpointNotificationCallback);

    SECTION("IMMDeviceCollection");
    SLOT(IMMDeviceCollectionVtbl, GetCount);
    SLOT(IMMDeviceCollectionVtbl, Item);

    SECTION("IMMDevice");
    SLOT(IMMDeviceVtbl, Activate);
    SLOT(IMMDeviceVtbl, OpenPropertyStore);
    SLOT(IMMDeviceVtbl, GetId);
    SLOT(IMMDeviceVtbl, GetState);

    SECTION("IPropertyStore (device friendly name)");
    SLOT(IPropertyStoreVtbl, GetCount);
    SLOT(IPropertyStoreVtbl, GetAt);
    SLOT(IPropertyStoreVtbl, GetValue);

    SECTION("IAudioClient");
    SLOT(IAudioClientVtbl, Initialize);
    SLOT(IAudioClientVtbl, GetBufferSize);
    SLOT(IAudioClientVtbl, GetStreamLatency);
    SLOT(IAudioClientVtbl, GetCurrentPadding);
    SLOT(IAudioClientVtbl, IsFormatSupported);
    SLOT(IAudioClientVtbl, GetMixFormat);
    SLOT(IAudioClientVtbl, GetDevicePeriod);
    SLOT(IAudioClientVtbl, Start);
    SLOT(IAudioClientVtbl, Stop);
    SLOT(IAudioClientVtbl, Reset);
    SLOT(IAudioClientVtbl, SetEventHandle);
    SLOT(IAudioClientVtbl, GetService);

    SECTION("IAudioRenderClient");
    SLOT(IAudioRenderClientVtbl, GetBuffer);
    SLOT(IAudioRenderClientVtbl, ReleaseBuffer);

    /* The neighbour of IAudioRenderClient, and the one thing section 6.2 of
     * the plan needs that a person with a Windows machine cannot give: wine
     * reimplements the same vtable, so these are as good here as on hardware.
     * The capture side hands back a frame count, flags and two timestamps where
     * the render side takes a frame count, so the shapes differ as well as the
     * slots. */
    SECTION("IAudioCaptureClient");
    SLOT(IAudioCaptureClientVtbl, GetBuffer);
    SLOT(IAudioCaptureClientVtbl, ReleaseBuffer);
    SLOT(IAudioCaptureClientVtbl, GetNextPacketSize);
    printf("  %-52s = %llu\n", "slots in IAudioCaptureClientVtbl",
           (unsigned long long)(sizeof(IAudioCaptureClientVtbl) / sizeof(void *)));

    SECTION("IAudioClock (the honest playhead)");
    SLOT(IAudioClockVtbl, GetFrequency);
    SLOT(IAudioClockVtbl, GetPosition);
    SLOT(IAudioClockVtbl, GetCharacteristics);

    SECTION("ISimpleAudioVolume (per-application volume)");
    SLOT(ISimpleAudioVolumeVtbl, SetMasterVolume);
    SLOT(ISimpleAudioVolumeVtbl, GetMasterVolume);
    SLOT(ISimpleAudioVolumeVtbl, SetMute);
    SLOT(ISimpleAudioVolumeVtbl, GetMute);

    SECTION("IAudioStreamVolume (one stream beside the others of its session)");
    SLOT(IAudioStreamVolumeVtbl, GetChannelCount);
    SLOT(IAudioStreamVolumeVtbl, SetChannelVolume);
    SLOT(IAudioStreamVolumeVtbl, GetChannelVolume);
    SLOT(IAudioStreamVolumeVtbl, SetAllVolumes);
    SLOT(IAudioStreamVolumeVtbl, GetAllVolumes);

    SECTION("IAudioSessionControl (the name the volume mixer shows)");
    SLOT(IAudioSessionControlVtbl, GetState);
    SLOT(IAudioSessionControlVtbl, GetDisplayName);
    SLOT(IAudioSessionControlVtbl, SetDisplayName);
    SLOT(IAudioSessionControlVtbl, GetIconPath);
    SLOT(IAudioSessionControlVtbl, SetIconPath);
    SLOT(IAudioSessionControlVtbl, RegisterAudioSessionNotification);
    SLOT(IAudioSessionControlVtbl, UnregisterAudioSessionNotification);

    /* The mixer half: everyone else's sessions, which is what the Windows
     * volume mixer itself is built on. IAudioSessionControl2 extends
     * IAudioSessionControl, so its own methods start after that interface ends
     * -- and getting that boundary wrong calls a base method with a derived
     * signature, which is the failure mode this whole file exists to prevent. */
    SECTION("IAudioSessionManager2 (every session on a device)");
    SLOT(IAudioSessionManager2Vtbl, GetAudioSessionControl);
    SLOT(IAudioSessionManager2Vtbl, GetSimpleAudioVolume);
    SLOT(IAudioSessionManager2Vtbl, GetSessionEnumerator);
    SLOT(IAudioSessionManager2Vtbl, RegisterSessionNotification);
    SLOT(IAudioSessionManager2Vtbl, UnregisterSessionNotification);
    SLOT(IAudioSessionManager2Vtbl, RegisterDuckNotification);
    SLOT(IAudioSessionManager2Vtbl, UnregisterDuckNotification);

    SECTION("IAudioSessionEnumerator");
    SLOT(IAudioSessionEnumeratorVtbl, GetCount);
    SLOT(IAudioSessionEnumeratorVtbl, GetSession);

    SECTION("IAudioSessionControl2 (identity of somebody else's session)");
    SLOT(IAudioSessionControl2Vtbl, GetState);
    SLOT(IAudioSessionControl2Vtbl, GetDisplayName);
    SLOT(IAudioSessionControl2Vtbl, GetIconPath);
    SLOT(IAudioSessionControl2Vtbl, GetGroupingParam);
    SLOT(IAudioSessionControl2Vtbl, RegisterAudioSessionNotification);
    SLOT(IAudioSessionControl2Vtbl, UnregisterAudioSessionNotification);
    SLOT(IAudioSessionControl2Vtbl, GetSessionIdentifier);
    SLOT(IAudioSessionControl2Vtbl, GetSessionInstanceIdentifier);
    SLOT(IAudioSessionControl2Vtbl, GetProcessId);
    SLOT(IAudioSessionControl2Vtbl, IsSystemSoundsSession);
    SLOT(IAudioSessionControl2Vtbl, SetDuckingPreference);

    /* No IAudioMeterInformation section. mingw-w64 forward-declares the
     * interface and defines neither its vtable nor its IID, so this toolchain
     * cannot measure it -- and a GUID written from memory is exactly what this
     * file exists to prevent. Peak levels wait for a toolchain that can print
     * them rather than being guessed now. */

    /* Two interfaces we implement rather than call, so their slot counts matter
     * as much as their indices: a vtable shorter than the shell expects means it
     * calls through whatever memory follows it. */
    SECTION("IAudioSessionNotification (a session appearing)");
    SLOT(IAudioSessionNotificationVtbl, OnSessionCreated);
    printf("  %-52s = %llu\n", "slots in IAudioSessionNotificationVtbl",
           (unsigned long long)(sizeof(IAudioSessionNotificationVtbl) / sizeof(void *)));

    SECTION("IAudioSessionEvents (a session changing under us)");
    SLOT(IAudioSessionEventsVtbl, OnDisplayNameChanged);
    SLOT(IAudioSessionEventsVtbl, OnIconPathChanged);
    SLOT(IAudioSessionEventsVtbl, OnSimpleVolumeChanged);
    SLOT(IAudioSessionEventsVtbl, OnChannelVolumeChanged);
    SLOT(IAudioSessionEventsVtbl, OnGroupingParamChanged);
    SLOT(IAudioSessionEventsVtbl, OnStateChanged);
    SLOT(IAudioSessionEventsVtbl, OnSessionDisconnected);
    printf("  %-52s = %llu\n", "slots in IAudioSessionEventsVtbl",
           (unsigned long long)(sizeof(IAudioSessionEventsVtbl) / sizeof(void *)));

    SECTION("session state");
    VALUE(AudioSessionStateInactive);
    VALUE(AudioSessionStateActive);
    VALUE(AudioSessionStateExpired);

    SECTION("IMMNotificationClient (we implement this one, so slots are ours to fill)");
    SLOT(IMMNotificationClientVtbl, OnDeviceStateChanged);
    SLOT(IMMNotificationClientVtbl, OnDeviceAdded);
    SLOT(IMMNotificationClientVtbl, OnDeviceRemoved);
    SLOT(IMMNotificationClientVtbl, OnDefaultDeviceChanged);
    SLOT(IMMNotificationClientVtbl, OnPropertyValueChanged);
    printf("  %-52s = %llu\n", "slots in IMMNotificationClientVtbl",
           (unsigned long long)(sizeof(IMMNotificationClientVtbl) / sizeof(void *)));

    SECTION("GUIDs");
    GUID_OF(CLSID_MMDeviceEnumerator);
    GUID_OF(IID_IMMDeviceEnumerator);
    GUID_OF(IID_IMMNotificationClient);
    GUID_OF(IID_IAudioClient);
    GUID_OF(IID_IAudioRenderClient);
    GUID_OF(IID_IAudioCaptureClient);
    GUID_OF(IID_IAudioClock);
    GUID_OF(IID_ISimpleAudioVolume);
    GUID_OF(IID_IAudioStreamVolume);
    GUID_OF(IID_IAudioSessionControl);
    GUID_OF(IID_IAudioSessionManager2);
    GUID_OF(IID_IAudioSessionControl2);
    GUID_OF(IID_IAudioSessionEnumerator);
    GUID_OF(IID_IAudioSessionNotification);
    GUID_OF(IID_IAudioSessionEvents);
    GUID_OF(IID_IUnknown);

    SECTION("WAVEFORMATEX / WAVEFORMATEXTENSIBLE");
    OFFSET(WAVEFORMATEX, wFormatTag);
    OFFSET(WAVEFORMATEX, nChannels);
    OFFSET(WAVEFORMATEX, nSamplesPerSec);
    OFFSET(WAVEFORMATEX, nAvgBytesPerSec);
    OFFSET(WAVEFORMATEX, nBlockAlign);
    OFFSET(WAVEFORMATEX, wBitsPerSample);
    OFFSET(WAVEFORMATEX, cbSize);
    SIZE(WAVEFORMATEX);
    OFFSET(WAVEFORMATEXTENSIBLE, Samples);
    OFFSET(WAVEFORMATEXTENSIBLE, dwChannelMask);
    OFFSET(WAVEFORMATEXTENSIBLE, SubFormat);
    SIZE(WAVEFORMATEXTENSIBLE);
    VALUE(WAVE_FORMAT_PCM);
    HEX(WAVE_FORMAT_EXTENSIBLE);

    /* What the extensible form is for. wFormatTag alone says PCM or nothing:
     * it cannot say float, it cannot say which of the sample's bits carry
     * signal, and it cannot say what each channel is. All three arrive through
     * the tail below, and a client that writes only WAVEFORMATEX is a client
     * that can send S16 and nothing else. */
    /* Built from the header's own STATIC_ initialisers rather than referenced
     * by name: ksmedia.h declares the two symbols and no import library defines
     * them, so a reference does not link. The initialiser is the same text the
     * declaration is generated from, which is what makes this a reading of the
     * header and not a memory of it. */
    SECTION("KSDATAFORMAT subtypes (what wFormatTag cannot say)");
    {
        static const GUID subtype_pcm = { STATIC_KSDATAFORMAT_SUBTYPE_PCM };
        static const GUID subtype_float = { STATIC_KSDATAFORMAT_SUBTYPE_IEEE_FLOAT };
        print_guid("KSDATAFORMAT_SUBTYPE_PCM", &subtype_pcm);
        print_guid("KSDATAFORMAT_SUBTYPE_IEEE_FLOAT", &subtype_float);
    }

    /* The channel mask. FFmpeg's own layout bits were chosen to line up with
     * these, which is convenient and is not a reason to write them from memory:
     * the mapping is asserted against this table by a test rather than assumed
     * from the coincidence. */
    SECTION("SPEAKER_* (one bit per channel position)");
    HEX(SPEAKER_FRONT_LEFT);
    HEX(SPEAKER_FRONT_RIGHT);
    HEX(SPEAKER_FRONT_CENTER);
    HEX(SPEAKER_LOW_FREQUENCY);
    HEX(SPEAKER_BACK_LEFT);
    HEX(SPEAKER_BACK_RIGHT);
    HEX(SPEAKER_FRONT_LEFT_OF_CENTER);
    HEX(SPEAKER_FRONT_RIGHT_OF_CENTER);
    HEX(SPEAKER_BACK_CENTER);
    HEX(SPEAKER_SIDE_LEFT);
    HEX(SPEAKER_SIDE_RIGHT);
    HEX(SPEAKER_TOP_CENTER);
    HEX(SPEAKER_TOP_FRONT_LEFT);
    HEX(SPEAKER_TOP_FRONT_CENTER);
    HEX(SPEAKER_TOP_FRONT_RIGHT);
    HEX(SPEAKER_TOP_BACK_LEFT);
    HEX(SPEAKER_TOP_BACK_CENTER);
    HEX(SPEAKER_TOP_BACK_RIGHT);
    HEX(SPEAKER_RESERVED);

    /* The named masks, which are what the per-position bits above have to add
     * up to. A layout assembled from the bits and compared against one of these
     * is the check that replaces believing the two orderings coincide. */
    SECTION("KSAUDIO_SPEAKER_* (whole layouts, for the cross-check)");
    HEX(KSAUDIO_SPEAKER_MONO);
    HEX(KSAUDIO_SPEAKER_STEREO);
    HEX(KSAUDIO_SPEAKER_QUAD);
    HEX(KSAUDIO_SPEAKER_SURROUND);
    HEX(KSAUDIO_SPEAKER_5POINT1);
    HEX(KSAUDIO_SPEAKER_5POINT1_SURROUND);
    HEX(KSAUDIO_SPEAKER_7POINT1);
    HEX(KSAUDIO_SPEAKER_7POINT1_SURROUND);

    SECTION("PROPVARIANT / PROPERTYKEY (the friendly name)");
    OFFSET(PROPVARIANT, vt);
    OFFSET(PROPVARIANT, pwszVal);
    SIZE(PROPVARIANT);
    SIZE(PROPERTYKEY);
    print_guid("PKEY_Device_FriendlyName.fmtid", &PKEY_Device_FriendlyName.fmtid);
    VALUE(PKEY_Device_FriendlyName.pid);
    VALUE(VT_LPWSTR);

    SECTION("enums and flags");
    VALUE(eRender);
    VALUE(eCapture);
    VALUE(eConsole);
    VALUE(eMultimedia);
    VALUE(eCommunications);
    HEX(DEVICE_STATE_ACTIVE);
    VALUE(AUDCLNT_SHAREMODE_SHARED);
    VALUE(AUDCLNT_SHAREMODE_EXCLUSIVE);
    HEX(AUDCLNT_STREAMFLAGS_EVENTCALLBACK);
    HEX(AUDCLNT_STREAMFLAGS_NOPERSIST);
    HEX(AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM);
    HEX(AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY);
    HEX(AUDCLNT_BUFFERFLAGS_SILENT);
    /* The capture side's own flags, which the render side has no equivalent
     * of: a consumer that ignores them treats a discontinuity as audio. */
    HEX(AUDCLNT_BUFFERFLAGS_DATA_DISCONTINUITY);
    HEX(AUDCLNT_BUFFERFLAGS_TIMESTAMP_ERROR);
    HEX(CLSCTX_ALL);
    HEX(COINIT_MULTITHREADED);
    HEX(COINIT_APARTMENTTHREADED);

    SECTION("HRESULTs worth naming");
    HEX(S_OK);
    HEX(S_FALSE);
    HEX(E_NOINTERFACE);
    HEX(E_POINTER);
    HEX(E_OUTOFMEMORY);
    HEX(AUDCLNT_E_DEVICE_INVALIDATED);
    HEX(AUDCLNT_E_NOT_INITIALIZED);
    HEX(AUDCLNT_E_ALREADY_INITIALIZED);
    HEX(AUDCLNT_E_UNSUPPORTED_FORMAT);
    HEX(AUDCLNT_E_DEVICE_IN_USE);
    HEX(AUDCLNT_E_BUFFER_TOO_LARGE);
    HEX(AUDCLNT_E_BUFFER_SIZE_ERROR);
    HEX(AUDCLNT_E_SERVICE_NOT_RUNNING);
    HEX(AUDCLNT_S_BUFFER_EMPTY);
    /* Hand-computed once as a two's complement and wrong by 65290. It is a
     * value the binding compares against, so it is measured like the rest. */
    HEX(RPC_E_CHANGED_MODE);

    /* REFERENCE_TIME is 100-nanosecond units. Every duration in this API is in
     * them, and getting the factor wrong is a buffer off by a factor of ten. */
    SECTION("time base");
    printf("  %-52s = %llu\n", "REFERENCE_TIME units per second", 10000000ULL);
    SIZE(REFERENCE_TIME);

    return 0;
}
