<div align="center">
  <h1>libsound</h1>
</div>

<div align="center">

[![License](https://img.shields.io/badge/license-Apache_2.0-86dbd7?style=for-the-badge&logoColor=D9E0EE&labelColor=1E202B)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-22+-BB86FC?style=for-the-badge&logo=openjdk&logoColor=D9E0EE&labelColor=1E202B)](#)
[![Maven Central](https://img.shields.io/badge/maven--central-0.4.2-86dbce?style=for-the-badge&logoColor=D9E0EE&labelColor=1E202B)](https://central.sonatype.com/search?q=dev.hivens.libsound)

</div>

<div align="center">
  <h3>Low-latency audio, the system mixer, and a media session for JVM 22+ via Project Panama.</h3>
</div>

---

The audio-control layer between an application and the OS: what this process
plays, what every other process is playing, and what the desktop does about any
of it. A named output stream with system-level volume and device selection, the
mixer surface for everyone else's streams, and a media session the desktop can
see and control. It does **not** decode: that is
[`skinema`](https://github.com/Kitty-Hivens/skinema)'s job, and duplicating it
would be a defect.

It does not change samples either, and that is a boundary rather than a gap.
This library describes audio and carries it. Converting it — resampling,
downmixing, narrowing a bit depth, an equaliser — belongs on the other side of
a seam, in something published separately that a consumer chooses to add. Put
that inside and the library becomes a combine harvester, and our own mistakes
about it become unremovable without forking. The seam is the public `AudioSink`,
documented there and asserted by a fixture, and `libsound-dsp` is the first
thing hanging off it.

Four things it is for. **Low latency**, because audio arriving a fifth of a
second late is audio that arrived wrong. **Native sound instead of JavaSound**,
with the stream identity, device control and capture the fallback cannot reach.
**MPRIS**, in both directions. And **a plugin seam deep enough to build on**, so
the sound control a phone has can be brought to the JVM without this library
having to grow it.

| Platform | Tier                                                                                                  |
|----------|-------------------------------------------------------------------------------------------------------|
| Linux    | First class. Every feature lands here first and stays supported.                                      |
| Windows  | Experimental. Ships, reports its capabilities honestly, never blocks a release.                       |
| macOS    | Output only. The CoreAudio sink stays and stays tested on every push, and nothing new is added there. |

Buffers default to 40 ms on Linux and a caller can ask for less by name, the
writing thread can be promoted to real-time priority through RealtimeKit, and
what the server actually granted is reported rather than assumed. The other
three backends take a caller's own number, held like every backend's to
between 1 ms and 2 s, and otherwise hold 200 ms, and say so by withholding
`LOW_LATENCY`. Capture is here on Linux, including recording
one application's output on its own, and so is the device half of a mixer:
volume and mute on the devices themselves, card profiles, ports, and devices
that do not exist in hardware, with everything it changes put back when it
closes.

A format says what the media is rather than only how wide it is: five sample
encodings, a channel layout naming each channel, and how many of a sample's bits
carry signal. What a given sink will take is asked through `accepts` and
`acceptedEncodings` before an open rather than discovered by one, and whether
the layout is honoured or only counted is `CHANNEL_PLACEMENT`.

**PipeWire is spoken natively as well as through its PulseAudio server**, and
the difference is what the compatibility layer can say rather than how fast it
is. The layer carries eighteen of the thirty-six channel positions a decoder
sends and has no 64-bit float at all, so four of the forty layouts FFmpeg names
came back as the machine being unable to play the file. The native backend takes
every one of them and passes the same contract suites. It also lists devices,
reads which one is default out of the object the session manager writes it into,
carries each device's own volume, and can record one application's output.

On the same graph the two report the same capabilities but one: the sample cache,
which is a feature of the PulseAudio protocol rather than of the graph.

The native path is what `AudioBackends.open` returns on Linux, with libpulse
below it for the machine running real PulseAudio, where there is no graph to
reach. A machine running PipeWire without `pipewire-pulse` is the other way
round: there is no PulseAudio socket for libpulse to connect to, and the native
path is what keeps that machine off JavaSound. A consumer that needs the sample
cache asks for it and gets the rung that has it, rather than losing it to a
promotion:

```kotlin
AudioBackends.open("Example", setOf(Capability.SAMPLE_CACHE))
```

Which backend won is the first line either of them logs, and
`-Dlibsound.backend=` pins one for anybody comparing them. `-Dlibsound.mixer=`
does the same for the mixer, and is the only way to reach the native one on a
desktop that carries `pipewire-pulse`.
MPRIS carries repeat, shuffle and fullscreen in both directions, each optional
the way the specification means it: a player with no queue to repeat does not
advertise the property, so a widget draws no button for it.
[docs/PLAN.md](docs/PLAN.md) specifies what is left, which is the Windows half
of capture and the two MPRIS interfaces that describe a queue. Everything
described below is in and exercised.

For any JVM desktop application that draws its own UI -- whether it wants to be a
first-class citizen of the desktop's audio stack rather than an anonymous client
row in the mixer, or whether it *is* the mixer. A sibling to
[`libtray`](https://github.com/Kitty-Hivens/libtray) and
[`libnotify`](https://github.com/Kitty-Hivens/libnotify): same binding
discipline, pure `java.lang.foreign`, no JNI, no JNA, no GLib on Linux. Unlike
skinema it ships no natives at all -- it binds to the libpulse and libdbus the
system already has.

**GraalVM native image.** Each jar carries its own reachability metadata under
`META-INF/native-image/dev.hivens/<artifact>/`, which `native-image` picks up off
the classpath, and it has to: every downcall here is linked from a descriptor
built at runtime and every callback is found by name, so an image's analysis can
infer none of it, and a shape the metadata is missing aborts the call that needs
it instead of failing the build. Pass `--enable-native-access=ALL-UNNAMED` to
`native-image` as well.

Those files are rendered from the code rather than recorded from a run: each
module declares what it binds, the backends bind from the same declarations, and
a test fails when the shipped file and the code disagree. So the jars carry
every platform's calls, including the Windows and macOS ones no Linux machine
could ever reach. CI then builds the Linux check programs as images on every
push and runs them, using GraalVM for JDK 25: the native PipeWire path, libpulse,
both mixers, the JavaSound fallback, MPRIS and the bus. An image on macOS or
Windows is untested rather than unsupported, which
[docs/TESTING.md](docs/TESTING.md) and
[docs/TESTING-WINDOWS.md](docs/TESTING-WINDOWS.md) say how to change.

**[Read the guide](docs/GUIDE.md)** -- playing audio, quieting everybody else,
and being a player the desktop knows about. Every example in it is compiled, and
the build fails if the page and the code drift apart.

**The API reference** is the KDoc, published with every release and browsable a
module at a time: [core](https://javadoc.io/doc/dev.hivens/libsound-core),
[audio](https://javadoc.io/doc/dev.hivens/libsound-audio),
[session](https://javadoc.io/doc/dev.hivens/libsound-session),
[dsp](https://javadoc.io/doc/dev.hivens/libsound-dsp). Worth reading rather than
skimming: `AudioSink` carries the rules a consumer's clock rides on, and every
capability says what its absence means. A public symbol with no documentation
fails the build, so none of those pages is blank.

Writing a decoder that feeds this? The guide's **Handing PCM over** section is
the seam from the other side: what to hand over, what comes back, and the three
questions everybody asks first, of which the first is who resamples.

<details>
  <summary>Modules</summary>

| Artifact           | What it is                                                                                                                                                                                                                                   |
|--------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `libsound-core`    | Types and contracts. Zero dependencies, Java 17 floor, no Panama. Compile against this without pulling any backend.                                                                                                                          |
| `libsound-audio`   | The sound server: our own output channel and everyone else's streams. PulseAudio, PipeWire, CoreAudio and JavaSound exercised. WASAPI output and mixer exercised under wine and awaiting hardware.                                           |
| `libsound-session` | The media session: publish our own, read and drive everyone else's. MPRIS, SMTC and MPNowPlayingInfoCenter.                                                                                                                                  |
| `libsound-dsp`     | Processing: gain, biquad, limiter and a tap, as sinks that wrap a sink. Depends on the contracts alone, so nothing that only plays audio carries it.                                                                                         |
| `libsound-dbus`    | Internal plumbing, not an API. Both modules above talk to a bus, a Kotlin `internal` cannot cross a module boundary, and a consumer's classpath has to hold what they call. Every type in it is fenced behind an opt-in marker that says so. |

Split so a consumer pays only for what it uses -- MPRIS without libpulse, an
output channel without D-Bus. The fourth is the exception, and a mechanical one:
the audio module reaches RealtimeKit on the system bus for a writing thread that
wakes on time, and the code that knows how to make that call already existed in
the session module.
</details>

<details>
  <summary>Why the sink contract is written down</summary>

An audio sink's signatures are the easy half. A consumer driving an
audio/video clock from the playhead depends on behaviours no signature states,
and a backend can implement every method correctly while breaking
synchronisation in ways that look like decoder bugs: opening the device paused,
restarting the frame count somewhere other than zero, returning from a write
before the device took the bytes, letting the position drift while stopped.

`AudioSink`'s documentation states each rule and the reason it exists, and
`AudioSinkContract` in the test fixtures is those rules as assertions. A backend
that passes it is a backend a clock can ride on.

Two of them exist because no platform's own counter answers the question the
contract asks -- how many frames have been played since `open`. JavaSound's
`flush` credits the discarded tail as played and jumps the playhead *forward*;
WASAPI's `Reset` restarts the device clock and would take it *back to zero*.
Both are corrected, in opposite directions, so a consumer sees one meaning.
</details>

<details>
  <summary>Capabilities are queried, not discovered by failing</summary>

macOS has no per-application volume. A JavaSound fallback has no stream identity
and no device selection. Foreign session reading needs a private framework on
macOS and does not exist there in public API.

So a backend reports what it can do before a consumer offers it, and a settings
screen asks before drawing a control that could not work.
</details>

<details>
  <summary>Numbers come from an oracle, never from memory</summary>

Struct offsets, vtable slot indices and interface GUIDs are printed by small C
programs in `tools/`, compiled against the real headers and run -- the Windows
one cross-compiled and run under wine. They are transcribed into the ABI tables,
never guessed, and rerunning them is the first step of any version bump.

The same tool checks the result. Wine is a poor oracle for behaviour and a good
one for ABI: it does not emulate anything, it reimplements the same interfaces
with the same slots and GUIDs, because otherwise real Windows programs would not
run on it. So CI runs the audible check on a Windows JVM under wine, and a wrong
slot becomes a red build rather than a bug report a week later.

This is not ceremony. The sibling libraries inferred one struct size instead and
wrote past an allocation on every call through two shipped releases. On this
library the discipline caught a wrong vtable slot on its first use:
`IAudioSessionControl::RegisterAudioSessionNotification` is slot 10, not 8,
because two grouping-parameter methods sit between it and the one before.
Nothing checks a slot index at runtime.
</details>

<details>
  <summary>Distributions: musl, NixOS, and anything else with no /usr/lib</summary>

Every Linux library is asked for by **soname** first (`libpulse.so.0`,
`libdbus-1.so.3`, `libpipewire-0.3.so.0`) and never by a hardcoded
`/usr/lib/...`, which a distribution that keeps no `/usr/lib` could never
satisfy. Where no name reaches the library,
[`solibfinder`](https://github.com/Kitty-Hivens/solibfinder) looks further: the
path in `-Ddev.hivens.libpulse`, `-Ddev.hivens.libdbus` or
`-Ddev.hivens.libpipewire`, the directories in `java.library.path` and
`NIX_LD_LIBRARY_PATH`, and the copy other processes of the same user have open,
read from their `/proc/<pid>/maps`, when nobody else can write to it. A library found nowhere is logged at info
with the property that would point at it, and the backend falls back.

**NixOS, measured rather than reasoned about.** On a filesystem where
`/usr/lib` and `/lib` carry no libpulse at all and the only copy is in the
store, `dlopen` on a bare soname finds nothing: it searches `LD_LIBRARY_PATH`,
then a cache and a `/usr/lib` that are not there. Point the search path at the
store and the same tree runs every Pulse suite -- backend, mixer and contract --
without a failure. That stays the dependable answer for a packaged application,
because the copy another process has open is there only while some process has
it open.

None of which is particular to this library: it is what any JVM program that
opens a system library at runtime meets there, and packaging is where it is
answered.

```nix
wrapProgram $out/bin/your-app \
  --prefix LD_LIBRARY_PATH : ${lib.makeLibraryPath [ libpulseaudio dbus ]}
```

Those two attributes resolve to the store directories holding `libpulse.so.0`
and `libdbus-1.so.3`. For a process nobody packaged, `programs.nix-ld` covers
the same ground.

Working on this repository needs the same thing, so `flake.nix` carries it:
`nix develop` puts a JDK, a sound server, a session bus and that search path in
place, and `./gradlew build` then runs whole. A CI row enters that shell on
every push rather than trusting it -- naming a package version is what makes a
flake rot, and a shell nobody enters rots quietly.

**musl is exercised, not assumed.** A CI row builds and tests inside Alpine on
every push, against a real PulseAudio and a real session bus -- the same suites
the glibc row runs, audio, mixer and MPRIS alike, and held to the same
`LIBSOUND_REQUIRE`, so a backend that turns out to be unavailable fails the row
instead of skipping it.

Alpine is also the first machine on which `DUCKS_OTHERS` came back true, which
is a useful accident: the same probe answers false on a PipeWire desktop, so it
is reading the system rather than returning a constant.
</details>

<details id="status">
  <summary>Status</summary>

**0.4.2, and deliberately a 0.** Published so something can depend on it and
so the naming stops being free to change at the keyboard, which is what
publication is for. What 0 means here is what semantic versioning says it
means: the surface will shift, and a release that shifts it says so in this
changelog rather than in a surprise at somebody's next build.

```kotlin
implementation("dev.hivens:libsound-core:0.4.2")     // contracts, no backend
implementation("dev.hivens:libsound-audio:0.4.2")    // playback, capture, the mixer
implementation("dev.hivens:libsound-session:0.4.2")  // media sessions
implementation("dev.hivens:libsound-dsp:0.4.2")      // gain, filter, limiter, tap
```

`libsound-dbus` arrives on its own with the two that need it, and is not
something to depend on directly.

| Area                                   | State                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
|----------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Contracts and core                     | Done. Types, sink and session contracts, ring buffer, pull pump, fake backend, contract suite.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| Linux audio (PipeWire natively)        | Done and exercised, and what `AudioBackends.open` returns on Linux. Streams in both directions on a `pw_stream`, a POD encoder and decoder checked against `spa_pod_builder`'s own bytes, a device list from the registry with each device's own volume, the default read out of the metadata object the session manager writes it into, one application's output recordable on its own, and a slider in the desktop's mixer for each volume group. Both contract suites pass against a live graph.                                                                                                                                                      |
| Linux audio (libpulse)                 | Done and exercised, and the rung below. Named stream with a media role, per-stream volume, volume groups, device enumeration and events, honest playhead. It reaches PulseAudio itself, and PipeWire through `pipewire-pulse`, which is also what the mixer talks to on an ordinary desktop.                                                                                                                                                                                                                                                                                                                                                             |
| Linux mixer (PipeWire natively)        | Done and exercised. Every stream in both directions with its volume, mute and device, moving one, each device's own volume and mute, the default, virtual devices laid out with the channel count they were asked for, several devices combined into one that plays to all of them, a level meter that records the row it is pointed at, and appear/change/depart events. Every setter waits for the graph's answer rather than for the request to go out. Cards, profiles and ports are absent: they are reachable on the graph and there is nowhere safe to exercise them, since the isolated server a suite runs against has no card by construction. |
| Linux mixer (libpulse)                 | Done and exercised. Every stream on the machine, its volume, mute and device, with events, per-stream level meters -- and everything it changes put back.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| JavaSound fallback                     | Done and exercised, with its capability set stating exactly what it loses.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| Windows audio (WASAPI)                 | Runs. Device enumeration, playback, playhead, volume and volume groups execute on every push against a Windows JVM under wine, and so does the sink contract suite -- the rules a consumer's clock rides on, asserted against a real WASAPI implementation rather than argued from the code. Gradle cannot run there, so the suite is started through the JUnit launcher directly. An application is one row in the system's mixer, and each volume group is a row beside it. What none of it checks is hardware: real devices need [docs/TESTING.md](docs/TESTING.md).                                                                                  |
| Windows mixer (IAudioSessionManager2)  | Enumeration, volume, mute and the same restore obligation as the Linux mixer, executing under wine. Per-session events are still unexecuted: wine answers `E_NOTIMPL` to `RegisterSessionNotification`, so only hardware can exercise that path. No routing at all -- Windows exposes no way to move another application's session, so the capability is absent rather than faked.                                                                                                                                                                                                                                                                       |
| Linux session (MPRIS)                  | Done and exercised on every push, under both libcs, on a session bus CI starts. Root and Player, including repeat, shuffle and fullscreen, each absent from the interface until a consumer publishes one, and the root's own methods delivered as commands rather than answered and dropped. The assertions are made through `gdbus` and `playerctl` rather than through our own marshalling, which would pass on a message no reader could parse.                                                                                                                                                                                                       |
| Windows session (SMTC)                 | Written and executed once on a Windows JVM under wine: metadata, playback state, timeline and media keys. Whether the lock screen shows it needs a person.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| macOS session (MPNowPlayingInfoCenter) | Written, and its suite runs on every push against the real framework. A process with no bundle can publish -- measured before any of it was written. Whether the widget shows it, and whether a media key arrives, needs a person.                                                                                                                                                                                                                                                                                                                                                                                                                       |
| macOS audio (CoreAudio)                | Done and exercised. Output unit fed from a ring buffer, device enumeration by uid, events, honest playhead. The contract suite runs on every push against a real output unit.                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| musl (Alpine)                          | The whole Linux surface -- audio, mixer and session -- built and tested inside Alpine on every push. Nothing native ships here, so what this row proves is that opening the system libraries by soname resolves under a musl loader too.                                                                                                                                                                                                                                                                                                                                                                                                                 |
| Low latency                            | Done on Linux and exercised. Named profiles from 200 ms down to 5, `PA_STREAM_ADJUST_LATENCY` so the request is one the server shortens its own path for, `minreq` at a quarter of it, and the granted number reported rather than assumed. Measured against pipewire-pulse: a 200 ms request came back as 150, 40 as 30, and 10 as 16. PipeWire runs a whole device at the shortest quantum any running stream asks for, so a short profile shortens it for every other application there as well.                                                                                                                                                      |
| Real-time writing thread               | Done on Linux and exercised. RealtimeKit on the system bus, `RLIMIT_RTTIME` set first because the daemon refuses a process without it, and the kernel's own answer read back out of `/proc` in the suite rather than the daemon's. Opt-in: the limit is process-wide, so it is not something a library takes on behalf of a caller that did not ask.                                                                                                                                                                                                                                                                                                     |
| Capture (Linux)                        | Done and exercised. `AudioSource` mirrors `AudioSink` rule for rule against its own contract suite, capture devices are listed with monitors marked as monitors, the mixer lists what is listening beside what is playing, and one application's output can be recorded on its own without a virtual device and without that application being told.                                                                                                                                                                                                                                                                                                     |
| Capture (fallback)                     | Done and exercised. `TargetDataLine` behind the same contract, losing the same things the fallback sink loses and one more: nothing there counts what went past unread.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| Capture (Windows, macOS)               | Absent. `IAudioCaptureClient`'s vtable slots have not come from an oracle yet, and macOS capture needs a bundle, a signature and a live user session, which no runner can provide.                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| Device and card control                | Done on Linux and exercised. Devices carry their own volume, mute, suspended state and ports; the mixer sets all of it, moves the default, switches card profiles, and creates virtual and combined sinks that it removes again.                                                                                                                                                                                                                                                                                                                                                                                                                         |
| Sample cache                           | Done on the libpulse backend, and probed rather than assumed: a silent frame is uploaded, looked up and removed at connect, because whether a server keeps a cache at all is a fact about the server. It is a feature of the PulseAudio protocol with nothing behind it in the graph, so the native backend has none and says so, and a consumer that needs one names it in `AudioBackends.open`.                                                                                                                                                                                                                                                        |
| GraalVM native image                   | Done on Linux and exercised. Each jar carries its own reachability metadata, rendered from the module's own declarations by a test that fails when the two disagree, so the files cover every platform a module speaks to rather than the one that recorded them. CI builds the check programs as images on every push and runs them: a shape the metadata is missing aborts there rather than in a consumer's binary, which is how the unregistered upcalls of both Linux backends were found. The fallback needed one thing besides metadata, which it now does for itself: the JDK's audio code reads `conf/sound.properties` out of `java.home`, and an image has no such directory. No image has been built on macOS or Windows yet. |
| macOS mixer                            | Will not exist: the platform has no per-application volume in any public API, so [`VolumeMixers.open`](libsound-audio/src/main/kotlin/dev/hivens/libsound/audio/VolumeMixers.kt) answers null there rather than pretending.                                                                                                                                                                                                                                                                                                                                                                                                                              |

Verified against a live PipeWire server through `pipewire-pulse`: both Linux
backends pass the same contract suite, the capture backend passes its mirror of
it, the mixer round-trips volume, mute and routing against real streams and real
devices, and the stream is visible in `pactl list sink-inputs` under the name and
media role it was given. macOS is
verified on CI against a real output unit, since its runners have one and
Windows runners do not -- which is why Windows is the platform that needs a
person and macOS is not.
</details>

<details>
  <summary>Checking a platform by hand</summary>

A backend that no runner can exercise reaches a release having never executed,
and a hardware suite that skips is the same shade of green as one that passes.
So `./gradlew smoke` is an audible check a person runs: it exercises the same
rules the contract asserts, prints a pass or failure for each, and then asks the
five questions no assertion can answer -- whether a tone was audible, whether
the desktop's mixer shows the stream under our name, whether the slider follows
our volume or stays where it belongs, whether stopping actually silenced the
device, and whether the applications it lists are the ones the system mixer
shows.

[docs/TESTING.md](docs/TESTING.md) is written for somebody who has never seen
this repository.
</details>

---

> Apache License 2.0 -- fork it, ship it, sell it. Patches welcome but not required.
