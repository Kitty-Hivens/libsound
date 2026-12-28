# Using libsound

What this library is for: playing audio as a named citizen of the desktop,
playing it soon rather than eventually, recording what a machine is hearing or
playing, finding out what any of that can actually do here, quieting everybody
else while something of yours plays, and being a player the desktop knows
about.

Every example below is compiled. They live in `AudioSamples.kt`,
`SessionSamples.kt` and `DspSamples.kt` in the test sources, and
`GuideSamplesTest` fails the build if this page and those files drift apart -- the same reason the ABI numbers come
from an oracle rather than from memory. An example that no longer compiles reads
exactly like one that does, and the person it misleads is the one who had no
other way to check.

Take what you use and nothing else. The contracts compile without any backend,
which is what an adapter wants:

```
dev.hivens:libsound-core:0.4.2       the contracts, no dependencies at all
dev.hivens:libsound-audio:0.4.2      playback, capture and the mixer
dev.hivens:libsound-session:0.4.2    media sessions, both directions
dev.hivens:libsound-dsp:0.4.2        gain, filter, limiter, tap
```

Feeding this from a decoder is a narrower question, and it has a section of its
own below: what to hand over, how the write paces a decode loop, and how a clock
reads back out of it.

## Playing something

```kotlin
val backend = AudioBackends.open("Example") ?: error("this machine cannot play audio at all")
backend.use {
    val sink = it.createSink(
        SinkConfig(
            applicationName = "Example",
            applicationId = "com.example.player",
            iconName = "audio-x-generic",
            mediaName = "Bus Stop",
            mediaRole = MediaRole.MUSIC,
        ),
    )
    sink.use { channel ->
        channel.open(AudioFormat(48_000, 2))
        // Returns when the device has taken the bytes, not when they
        // were queued. That is what lets a write loop double as a clock.
        channel.write(pcm, 0, pcm.size)
    }
}
```

`applicationName` is who is playing and `mediaName` is what. A row carrying only
the first puts the application on both of its lines, which tells a person nothing
the icon had not already said. Both Linux paths carry `mediaName`, Windows and
macOS drop it, and `Capability.STREAM_IDENTITY` is where that is written down.

`AudioBackends.open` returns null only when the JVM cannot play audio at all --
headless, or a container with no device. "No sound server" is not that case: the
JavaSound fallback covers it, and reports through its capabilities what it lost
on the way.

On Linux it tries PipeWire natively, then PipeWire or PulseAudio through
libpulse, then JavaSound. The two upper rungs report the same capabilities on
the same graph but one, `SAMPLE_CACHE`, which is a feature of the PulseAudio
protocol with nothing behind it in the graph. A consumer that uses it says so
and gets the rung that has it:

```kotlin
val backend = AudioBackends.open("Example", setOf(Capability.SAMPLE_CACHE))
```

That is the same question `capabilities` answers, asked one step earlier, and it
is for the consumer that cannot adapt: one that can should open plainly and hide
what is missing. A capability nothing on the machine offers returns null rather
than a backend that was already told it would not do.

The identity fields are not decoration. A stream with a name, an icon and a role
is a row a user recognises in their mixer and a target an EasyEffects rule can
address. Without them you are an anonymous client labelled with the JVM's
process name.

**`write` blocks until the device has taken the bytes.** That is the whole
pacing mechanism, and it is why a write loop needs no timer. A device you
stopped takes nothing, so a write against it waits until you start it again. A
server that died takes nothing either, and there the backends differ: PipeWire,
libpulse and WASAPI hear of it and the write throws `AudioException`, while on
CoreAudio and the JavaSound fallback it goes on waiting. A `read` does the same
on the backends that record. `close` ends the wait in every one of these cases,
and every backend is tested for it.

## Handing PCM over

Written for the other side of the seam: a decoder that has frames and wants them
heard. Interleaved, little-endian, one sample per channel per frame:

```kotlin
AudioFormat(sampleRate = 48_000, channels = 2, encoding = PcmEncoding.S16LE)
```

`S16LE` is what every backend must accept, and there are four others. `U8` is old
WAV and what derives from it. `S32LE` is where 24-bit content arrives, in the top
24 bits, because FFmpeg has no 24-bit sample format to send it in. `F32LE` is
float, which PipeWire and CoreAudio pass through without converting. `F64LE` is
rare sources and some filter outputs. A decoder with no reason to prefer one
sends `S16LE`.

**Ask what a sink takes rather than finding out.** Backends do not accept the
same set, and the differences are not small: two of them have no 64-bit float at
all, libpulse because the protocol has no name for one and WASAPI because the
engine refuses it whatever conversion is asked for, and the JavaSound fallback
takes whatever the JVM's default line takes, which is three of the five.
Speaking PipeWire natively is the one path that takes all five, which is most of
why that path exists.

```kotlin
if (sink.accepts(shape)) sink.open(shape)
return sink.acceptedEncodings
```

`accepts` is true exactly when `open` would not throw for want of the shape, and
the two are asserted against each other on every backend. So a ladder down from
what the media is towards the floor is a walk over `acceptedEncodings` rather
than a sequence of calls wrapped in `catch`, and it can be walked before anything
has been decoded. `open` still throws, and it throws `AudioException` rather than
an argument exception, so a consumer that would rather try than ask can. What it
must not do is treat a refusal as a bug: it is the answer to a question, and the
question has a cheaper form.

**Past stereo, say what the channels are.** `AudioFormat.layout` is what each
channel is, and therefore the order they are interleaved in:

```kotlin
return AudioFormat(48_000, 6, PcmEncoding.S16LE, ChannelLayout.SURROUND_5_1)
```

It defaults to whatever FFmpeg means by that many channels, so a stream that
declared nothing lands where FFmpeg would have put it. Ask
`Capability.CHANNEL_PLACEMENT` before trusting it: present, the backend tells the
device what each channel is and the layout is honoured exactly, and absent, only
the count goes across and the device applies its own convention, which is a
different rendering rather than a failure. Nothing to ask below three channels,
where every platform agrees. A layout naming a position the backend cannot
express is refused by `accepts` rather than carried with a channel missing, and
the way through is `ChannelLayout.unspecified(n)`, which takes the platform's own
ordering.

`AudioFormat.significantBits` is the other half of describing a sample: how many
of the bits carry signal, as against how wide the container is. It matters in
exactly one place and that place is common, since 24-bit content arrives as
`S32LE` with 24 significant bits, and packing 24 real bits into 24 is free while
packing 32 into 24 is a quiet loss. `bytesPerFrame`, `framesIn`, `bytesFor`,
`nanosFor` and `framesFor` carry the frame arithmetic and are worth using rather
than repeating: the duration conversions split into whole seconds plus a
remainder, because `frames * 1_000_000_000` leaves `Long`'s range after about
fifty-three hours at 48 kHz, which a long-running process reaches and a unit test
does not.

**Nobody here resamples, so do not resample for us.** Open the sink at the rate
the media actually is. The reason is not that resampling is hard or that the
platform is better at it: converting samples is an addon's work, and putting it
in the core would make our own mistakes about it unremovable without forking the
library, which is the outcome the plugin seam exists to prevent. The sound server
does it anyway, measured rather than assumed in every backend, so a 44.1 kHz file
on a 48 kHz graph is not your problem, and decoding it to 48 kHz yourself means
two conversions where one would do.

`length` on a write must be a whole number of frames. A partial frame is a
shifted stream from that point on, and nothing downstream can detect it.

**If you already have a loop, do not give a thread up to the write.** The
blocking write is the pacing a decode loop wants, and it is exactly wrong for a
consumer driving several streams or an event loop of its own: a thread parked in
a write is a thread not decoding the next frame and not answering a seek. Ask
what the device will take and write no more than that:

```kotlin
val room = sink.writableFrames().toInt()
if (room == 0) return false
val pcm = take(room) ?: return false
sink.write(pcm, 0, pcm.size)
```

A zero means the device is full, not that anything failed. The number is a floor
and only under one writer: the device drains on its own, so the true room can
grow between the answer and the write and never shrink, and a sink written to
from two threads has no meaningful answer to give.

If your decoder is shaped around a callback rather than a push loop, `PullPump`
drives a `PcmSource` into a sink and gives you the same pacing from the other
side. `PcmRingBuffer` is the bridge between two threads, and it keeps the two
failure directions apart: a device callback cannot wait, so a read short of data
fills the shortfall with silence and counts an underrun, while a producer can
wait and does.

### Reading the playhead

```kotlin
return format.nanosFor(sink.framePosition()) + sink.latencyNanos()
```

`framePosition` counts frames the device has actually played, not frames you have
written. `open` resets it to zero, `stop` freezes it, `start` resumes it. That
this arithmetic is in every consumer is a known wart rather than a design.

`latencyNanos` is how far ahead of the speaker the write head is, and
`Capability.TOTAL_LATENCY` says which number you are being given. Present, it is
the whole path: what is queued in the client, plus the server's share, plus the
device's own. Absent, it is what the client has queued and nothing else, because
that backend has no way to ask the hardware, and it is short by a fixed amount
that does not go away when a flush empties the queue. Either way, do not add your
own estimate of the missing part on top. A pacer that did would get it wrong
differently on every machine, which is why this number is specified rather than
left to each caller.

**A zero is not a backend saying it cannot tell.** None of them says that. A
zero is a sink that is not open, a queue with nothing in it, or a query the
server did not answer, and which of the last two you can be looking at follows
from `Capability.TOTAL_LATENCY`: where it is present the device's own share is
there for as long as the stream is, so a zero on an open sink is a query that
did not answer and will answer next time; where it is absent the number is your
own queue and a zero means you have written nothing the device has not taken.

Seeking is the one sequence that looks arbitrary and is not:

```kotlin
sink.stop()
sink.flush()
return sink.framePosition()
```

Reading the position before stopping samples a value the still-draining buffer is
about to move past, and re-anchoring a clock backwards is the one transition a
video pacer cannot absorb. `framePosition` need not be monotonic across a flush,
since some backends reconcile their counters around one, so carry the monotonic
clamp above the sink rather than asking the sink to invent numbers: a fabricated
position is worse than a visibly jumpy one.

Changing format mid-stream is `open` again. It replaces the stream, drops the
previous buffered tail, and restarts the frame position at zero, and a track at
another sample rate is exactly this.

## Asking for a shorter path

The default buffer is 40 ms. A player that never wants to stutter asks for
`RELAXED` and gets the 200 ms this library used to give everybody; a synth or a
game asks for `LOW` or `LOWEST`:

```kotlin
// A profile is a request rather than a promise: the graph's quantum is
// a floor under it, and what the server granted is what latencyNanos
// reports once the stream is open.
val sink = backend.createSink(
    SinkConfig(
        applicationName = "Example",
        latency = LatencyProfile.LOW,
        realtime = true,
    ),
)
sink.open(AudioFormat(48_000, 2))
if (Capability.REALTIME_THREAD !in sink.capabilities) {
    // The system refused the promotion, so the lowest profiles will
    // underrun under load. Worth saying in a settings screen rather
    // than letting a user pick a setting that crackles.
}
return sink
```

**A short profile is not yours alone.** PipeWire runs everything on a device at
one quantum and takes the shortest that any running stream there asks for. On a
desktop left at its defaults `LOW` takes the device from 1024 frames to 256 and
`LOWEST` takes it to 128, for every application playing through it, until your
stream is stopped or closed. That is the ordinary way to ask and nothing is
forced, but the machine wakes more often for it, and a program that was
comfortable at 1024 can start to crackle. Ask for the longest profile that does
the job. Those are the native backend's numbers. Through libpulse the server
asks for you and never for less than 256, and `BALANCED` already gets that.

**A profile is a request and a ceiling, not a promise.** The floor is the
graph's `clock.min-quantum`, which is 32 frames as shipped and 1024 in a virtual
machine, where the two short profiles leave the device as it was. The native
PipeWire backend has a floor of its own as well: it never queues less than 4096
frames, 85 ms at 48 kHz, so everything below `RELAXED` is equally long there.
Measured against pipewire-pulse on a 48 kHz graph, a 200 ms request came back as
150 ms, 40 ms as 30, and 10 ms as 16, and the libpulse sink logs what it asked
for and what it was granted at open. `latencyNanos` reports it at any time on
either. Whether that number
covers the device's own path or only what this client has queued is
`Capability.TOTAL_LATENCY`: the PipeWire, libpulse and WASAPI backends report
the whole path, and CoreAudio and the JavaSound fallback have no way to ask the
hardware and say so by withholding it.

**`realtime` asks the system for a writing thread that wakes on time.** It is
off by default because the grant is process-wide: RealtimeKit requires a limit
on how long the process may spend at real-time priority before it will hand any
out. A refusal is not fatal, and `Capability.REALTIME_THREAD` is how a consumer
finds out which happened.

Whether the target was too aggressive is a question with an answer:

```kotlin
// A latency target nobody can validate is a setting rather than a
// guarantee. Where the backend cannot count, the number is zero
// forever, which is what the capability tells apart.
if (Capability.UNDERRUN_COUNT !in backend.capabilities) return false
val before = sink.underrunCount()
play()
return sink.underrunCount() > before
```

A rise is an answer and a steady zero is not always the opposite of one. There
are two gaps a listener hears: the device asked for audio and there was too
little of it, and the device asked while this client was not there to answer. A
backend counting inside a callback sees the first and not the second, since a
callback that never ran counts nothing. The libpulse path reports both because
the server keeps its own account, and the native PipeWire path reports both
because the graph does and it asks. CoreAudio reports the first only. So back a
profile off when the number climbs, and on CoreAudio do not read a zero at the
shortest profiles as proof that nothing went wrong.

## A volume for each kind of sound

A desktop remembers one volume for an application, whatever it plays. An
application with sliders of its own, one for the music and one for its
notifications, names a group for each:

```kotlin
val music = VolumeGroup("music", "Music")
val sink = backend.createSink(
    SinkConfig(applicationName = "Example", applicationId = "com.example.player", volumeGroup = music),
)
sink.setVolume(settings.musicVolume)
sink.setMuted(settings.musicMuted)
sink.onVolumeChanged { settings.musicVolume = it }
sink.onMutedChanged { settings.musicMuted = it }
sink.open(AudioFormat(48_000, 2))
```

A group is a slider in the system's mixer and it is the same slider as the one in
your settings: `setVolume` moves it, and a person who moves it in the mixer is
heard through `onVolumeChanged` and `volume`. The mute button beside it goes the
same way, with `setMuted`, `onMutedChanged` and `isMuted`, and leaves the volume
alone. Store what the two handlers say, or the next start puts the slider back.
They are also called when a sink opens and the system puts the slider where it was
left, if nobody here has set it. As a rule it is a person they tell of, and now
and then another program or a policy of the system.

Windows draws one row for a group. Linux draws one for each open sink, and they
move together. The height is a matter of scale: a volume here is linear, and a
Linux mixer shows its cube root, so a slider of yours that should stand level with
the desktop's is drawn at `cbrt(volume)` and hands over its position cubed.

Every open sink of a backend that names a group plays at its volume, and the next
one starts there, so a player that opens a sink for each track sets nothing. It
also means that a fade is not a volume here. It would move the slider, and
`GainSink` below is what it wants instead.

The `id` is what the system files the volume under and nobody sees it. The `name`
is what a person reads beside the application, in their language. Keep the
application's id and the group's for good, and give the application its id before
the first release with a group in it: another one later is every slider back at
full. How well a system remembers a group from one run to the next is up to the
system, which is why your own settings keep it as well.

All of this works on every backend but for the mixer. `Capability.VOLUME_GROUPS`
says whether the group is a slider there and a person moving it is heard. Where it
is absent, as on macOS, the sinks of a group still share their volume and their
mute, and only your own settings can change them.

A sink in a group may go to the server without its `mediaRole` and under an id
that is not your application's, so build on neither. On Linux today the id is
`com.example.player/music`, because an application's id is all a volume can be
filed under there, and it matches no `.desktop` entry. The role stays behind
because a server acts on it for everybody: most versions of PipeWire's session
manager remember one volume for each role, so turning your music down would turn
down everybody's, and PulseAudio mutes music while a call lasts, which would look
like a mute somebody chose for your group. The mixers of this library know the
role all the same.

A sink that names no group has a volume of its own, and `setMuted` works on it
too. On Windows and on native PipeWire that volume is not the slider in the mixer
but a second one behind it, so the two multiply. Windows has one row for all such
sinks of an application, and none of them moves it. Over libpulse the volume is
the slider of the stream's own row.

The mute of such a sink shows in no mixer. On both Linux paths it is silence in
the samples, and the server is told nothing: most servers would remember it for
everything that plays music, and somebody else's player would start silent. Over
libpulse what is queued already is still heard, at most the latency you asked
for. The mute button in the mixer stays the person's own. A press on it is not
reported, and `setMuted(false)` does not undo it. An application whose mute should
be that button names a group.

## Recording

`AudioSource` is `AudioSink` reversed, rule for rule: open starts the device,
`read` blocks until the device has produced the frames, `close` unblocks a read
in flight.

```kotlin
// A capture stream shows in the desktop's privacy indicator, and the
// row that names the application reads exactly these fields.
val source = backend.createSource(
    SourceConfig(
        applicationName = "Example",
        applicationId = "com.example.recorder",
        iconName = "audio-input-microphone",
        mediaName = "Voice memo",
    ),
)
source.use {
    it.open(AudioFormat(48_000, 1))
    val frame = ByteArray(4_800 * 2)
    // Returns when the microphone has produced every byte, which is
    // what makes a recording loop need no timer of its own.
    it.read(frame, 0, frame.size)
    write(frame)
}
```

The input list and the output list are separate, and a monitor is not a
microphone:

```kotlin
// A monitor is what the machine is playing, offered back as something
// to record. Both are inputs and they are not interchangeable.
return backend.captureDevices().filter { !it.isMonitor }.map { it.id to it.name }
```

One application's output can be recorded on its own, without a virtual device,
without routing, and without that application knowing:

```kotlin
// That application's output and nothing else: not the desktop, not
// whatever else is playing through the same speakers. It is not told.
if (Capability.PER_STREAM_CAPTURE !in backend.capabilities) return null
return backend.createSource(
    SourceConfig(applicationName = "Example", captureStream = stream.id),
)
```

That is worth being plain about, which is why it is behind a capability and
said twice: it reads somebody else's audio.

## The devices themselves

`setVolume` quiets one application. This is the speaker everything plays
through:

```kotlin
// The other half of a mixer: one application quieted, and the device
// everything plays through. Put back by restoreAll, like a stream's.
if (Capability.DEVICE_VOLUME !in mixer.capabilities) return false
return mixer.setDeviceVolume(device.id, 0.5f)
```

A card's profile decides which devices exist at all, which is the bluetooth
headset that sounds good or has a working microphone:

```kotlin
// The bluetooth case: good playback, or the low quality mode that has a
// working microphone. Two profiles of one card.
//
// Asked for rather than assumed, the way the device volume above is.
// Not every mixer has cards: on Linux the one that speaks the graph
// directly does not, and it answers with an empty list rather than a
// wrong one, so a screen that skipped the question would draw a panel
// that stays empty and says nothing.
if (Capability.DEVICE_PROFILES !in mixer.capabilities) return emptyList()
return mixer.cards().flatMap { card ->
    card.profiles.filter { it.available }.map { card.id to it.name }
}
```

And a device that does not exist in hardware can be created, and other
applications moved into it:

```kotlin
// A device this process owns. close() removes whatever is left, which
// matters more here than for a volume: a virtual sink left behind is a
// device in a user's settings that nothing owns.
val bus = mixer.createVirtualSink("example_voice_bus") ?: return
mixer.streams()
    .filter { it.applicationName == game }
    .forEach { mixer.moveTo(it.id, bus) }
```

Linux has two mixers. The one that speaks the graph directly is what a machine
running PipeWire without `pipewire-pulse` gets, where before it had none at all,
and it covers everything the mixer over libpulse does except cards, profiles and
ports. The wider one is tried first, so naming a capability cannot change which
one you get on a machine that has both:

```kotlin
val mixer = VolumeMixers.open("Example", setOf(Capability.DEVICE_PROFILES))
```

What it does there is refuse. On the machine that has only the native mixer, a
consumer whose whole feature is a card's profile is told null, rather than being
handed a mixer and finding its card list empty. As with the backend, that is the
same question `capabilities` answers, asked one step earlier, and it is for the
consumer that cannot adapt rather than the one that can.

## Changing the audio on the way out

Processing is a sink that wraps a sink, and it lives in `libsound-dsp`, which
depends on the contracts alone. Nothing that only plays audio carries it.

The one most consumers want first is not a filter at all. A level meter, a
spectrum or a waveform needs the samples, and a consumer that plays audio
already has them: a tap is the shortest way to see them without a second copy
of the pipeline.

```kotlin
// Runs on whichever thread is writing, and holds that write up for as
// long as it takes. So it measures and hands the number over, and the
// drawing happens somewhere else.
return TapSink(sink) { samples, frames, channels ->
    var peak = 0f
    for (index in 0 until frames * channels) {
        val magnitude = kotlin.math.abs(samples[index])
        if (magnitude > peak) peak = magnitude
    }
    redraw(peak)
}
```

The rest stack, and the order is the signal path:

```kotlin
// Read outward: the limiter is nearest the device, so it sees what
// everything above it produced and is the last thing that can stop a
// peak reaching the speaker.
return GainSink(
    BiquadSink(
        LimiterSink(sink, thresholdDb = -1.0),
    ) { format -> Biquad.highPass(format.sampleRate, 80.0) },
    gain = 1.5f,
)
```

**A gain is not a volume.** `setVolume` goes to the system where the backend can
put it there, and for a sink in a volume group it is a slider in the desktop's
mixer that the user can move. A gain is arithmetic on the buffer and invisible
outside this process. Reach for the volume first, and for the gain when the
volume cannot express what you mean.

**None of these adds latency**, which is why they can be stacked without a
consumer's audio drifting away from its video. They process a write in place and
pass it on, so `latencyNanos` stays the device's. A decorator that does need to
hold frames, a resampler or anything with lookahead, owes five rules that
`AudioSink` documents and a fixture in the test artifact asserts, and the first
one it will meet is that a filter hiding its depth makes every consumer's
synchronisation wrong by exactly that much. One that starts from `AudioSink` and
not from `ProcessingSink` passes the mute and the volume handlers on by itself:
the compiler does not ask for them, and without them a person at the slider is
heard by nobody.

## Asking before you draw

```kotlin
if (Capability.DEVICE_SELECTION !in backend.capabilities) {
    // A JavaSound fallback cannot choose a device. Drawing the menu
    // anyway would offer a control that silently does nothing.
    return emptyList()
}
return backend.devices().map { it.id to it.name }
```

Capabilities are queried, never discovered by failing. They are fixed for the
backend's lifetime, so a settings screen may read them once at startup and build
itself from the answer.

This matters more than it looks. macOS has no per-application volume in any
public API; a JavaSound fallback has no stream identity and no device selection;
Windows will not let one application move another's audio to a different device.
A control drawn without asking is a control that does nothing, and the user has
no way to tell that from a bug in your application.

## Quieting everybody else

The reason this library has a mixer at all. Three mechanisms, and the order
matters.

**Prefer the media role.** It is enforced by the session manager and it vanishes
with the stream that asked for it. `Capability.DUCKS_OTHERS` says whether this
desktop acts on it, and few do:

```kotlin
// A role is enforced by the session manager and vanishes with the stream
// that asked for it. Direct volume does neither, which is why it is the
// fallback rather than the default: a process that lowers something and
// then crashes leaves a user with quiet audio and nothing to point at.
return SinkConfig(
    applicationName = "Example",
    // Also where the desktop does nothing about it. A sink that names no
    // role is MUSIC, and would go silent with the rest further down.
    mediaRole = MediaRole.VIDEO,
)
```

**Ask the players to pause.** Most music comes from a player that takes the media
keys, and "Driving everybody else" below shows how to press pause for it. A paused
player keeps its place in the song, a person sees at once why it is silent, and
nothing about its volume changes.

**Turn the rest down.** What has no player behind it, or should go on quietly,
can be turned down for a while and given back:

```kotlin
// Everybody's music and our own, and not the video, whose sink says that
// it is one. Few players say what they are, so the ones people have here
// are asked for by name as well.
val hush = mixer.hush(fade = Fade(millis = 800)) {
    it.mediaRole == MediaRole.MUSIC || it.applicationName in players
}
// Closing the hush brings the music back by the same fade. Closing the
// mixer does so at once, so it stays open for as long as the player does.
hush.use { playVideo() }
```

This reaches into other people's programs, and the desktop does not say who did
it: a slider moves or a mute lights up in the system's mixer. Say in your own
window that you turned the music down, and let a person switch it off. Neither
the hush nor its `close` waits for the fade.

Without a factor the streams go silent, and `to = 0.2f` leaves a fifth of what
each of them is at, balance and all. A player that starts meanwhile is turned
down at once. A person who touches a slider or a mute keeps what they set, and
the hush leaves that player alone from there, its next tracks included. A program
that sets its own volume counts as such a person, because the server does not say
which of the two it was. The sinks of your own application are turned down in
their samples, so a `VolumeGroup` never hears of it and the sliders in your
settings stay where they are.

A sound server remembers a volume for each application and hands it to the next
stream, so a player that changes track in the middle of a hush starts the next
one quietly. The mixer knows what it wrote and gives such a stream its volume
back, for as long as the mixer is open. Three things it cannot do. An application
that opens no stream between the end of the hush and the end of the mixer starts
its next one as it was left. So does everybody after a crash, and after a restart
of the sound server, since a mixer does not connect again. A silenced stream is
left muted with its slider where it was, so a person can undo that with one press.

A volume set by hand with `setVolume` is remembered the same way and goes back
with everything else:

```kotlin
// Undoes every change this process made and has not already undone, and
// ends every hush. close() calls it too, but a feature that ends with
// the video should not wait for the process to end.
mixer.restoreAll()
```

Volume and mute are recorded separately, and only what is still as you set it
goes back, so a restore never undoes what somebody did in the meantime.
`VolumeMixers.open` answers null on macOS, which has no per-application volume in
any public API: the video still plays there, over the music.

## Being a player the desktop knows about

```kotlin
val session = MediaSessions.open(
    SessionConfig(
        applicationName = "Example",
        identity = "Example Player",
        desktopEntry = "com.example.player",
        canRaise = true,
    ),
)
// Null is ordinary: no session bus, no backend on this platform yet, or
// another process already owns the name. Audio still plays without it.
return session
```

The media keys arrive through a handler, and it goes in before the first state
goes out. On Linux a player with no handler tells the desktop it cannot be
driven, and a widget that has read that draws dead buttons until it hears
otherwise:

```kotlin
// The desktop's media keys and panel widgets arrive here. The handler
// runs on a thread the library owns, so hop before touching UI state.
session.onCommand { command ->
    when (command) {
        SessionCommand.Pause -> pause()
        SessionCommand.Play -> resume()
        // What a keyboard has, one key for both.
        SessionCommand.PlayPause -> toggle()
        else -> Unit
    }
}
```

State goes out whole rather than field by field:

```kotlin
// The whole state at once, not field by field. What the desktop shows is
// one consistent picture, and publishing a title without the playback
// state that goes with it is how a widget ends up showing a new track
// as still paused.
session.publish(
    SessionState(
        playback = PlaybackState.PLAYING,
        metadata = TrackMetadata(
            title = "Bus Stop",
            artists = listOf("Example Artist"),
            album = "Example Album",
            durationMicros = 214_000_000,
            artUrl = "file:///home/example/cover.jpg",
            trackId = "example-track-1",
        ),
        positionMicros = 0,
        canPlay = true,
        canPause = true,
        canGoNext = true,
        canSeek = true,
    ),
)
```

A seek nobody asked you for has to be announced, or the desktop's widget keeps
extrapolating from the position it last knew about:

```kotlin
// A seek the desktop did not ask for has to be announced, or its widget
// keeps extrapolating from the position it last knew about.
session.seeked(positionMicros)
```

Repeat and shuffle are the two properties standing between a player and every
desktop widget that draws more than transport buttons. They are optional in the
protocol, and that is the whole design of them here:

```kotlin
session.onCommand { command ->
    when (command) {
        is SessionCommand.SetLoop -> setLoop(command.loop)
        is SessionCommand.SetShuffle -> setShuffle(command.shuffle)
        else -> Unit
    }
}
// A widget draws a repeat button for a player that publishes
// LoopStatus and draws none for one that leaves it null, so a radio
// stream publishes null rather than NONE.
//
// Copied from the state that came before rather than built fresh: a
// field left out is not "unchanged", it is that field's default, and a
// state assembled from scratch here would blank the title and every
// can-flag along with it.
session.publish(nowPlaying.copy(loop = LoopMode.PLAYLIST, shuffle = false))
```

**Every state is published whole.** A field left out of the next one is not
carried over, it is that field's default, and for these three the default is
that the property leaves the interface. Copy the state you last published and
change what moved.

**Null and `LoopMode.NONE` are different answers.** Null means the player has no
such notion, so the property is not on the interface at all: a desktop asking
for it gets an unknown property, and a widget that checked draws no button.
`NONE` means the player has a queue and is not repeating it. The same holds for
`shuffle`, and for `fullscreen` on the root interface, whose companion
`SessionConfig.canSetFullscreen` says whether the desktop may change it rather
than only read it.

None of this exists on the other two platforms yet, and the session says so
before a consumer publishes into nothing:
`Capability.SESSION_LOOP_SHUFFLE`, `Capability.SESSION_FULLSCREEN` and
`Capability.SESSION_RAISE_QUIT` are on `MediaSession.capabilities` beside
`SESSION_PUBLISH`. A settings screen asks them the way it asks every other one.

`Raise` and `Quit` arrive as commands too, and only where `canRaise` and
`canQuit` said they would be honoured. A desktop that offers "show the window"
and reaches a player which does nothing with it is the dead button the
capability query exists to prevent.

## Driving everybody else

```kotlin
val reader = SessionReaders.open() ?: return 0
return reader.use {
    it.players()
        // A player publishes whether it will accept being driven.
        // Calling a method it says it does not support is not a bug it
        // has to tolerate.
        .filter { player -> player.canControl && player.playback == PlaybackState.PLAYING }
        .count { player -> it.control(player.id, SessionCommand.Pause) }
}
```

The same properties are readable in that direction, and absent just as often:

```kotlin
return reader.players()
    // A player that publishes no repeat mode has none, so there is
    // nothing to turn off and no button to draw for it. The property is
    // optional, and absent is a common answer.
    .filter { it.canControl && it.loop != null }
    .filter { reader.control(it.id, SessionCommand.SetLoop(LoopMode.NONE)) }
    .map { it.id }
```

Controlling another player is a different kind of act from changing its volume.
A player publishes the methods it is willing to accept and says so through
`canControl`; calling one is taking it up on that offer. Changing a stream's
volume through the mixer asks nobody, which is why that side carries a restore
obligation and this one does not.

## Threads and lifetimes

Every handler -- `onCommand`, `onChange`, `onStreamsChanged`, `onDevicesChanged`
-- runs on a thread the library owns. Hop to your own before touching UI state.
None of them runs on the thread that delivers audio, deliberately: the natural
response to an event is to re-read the thing that changed, and doing that from
inside the sound server's own callback is how a process deadlocks itself.

Everything closeable is `AutoCloseable` and safe to close twice. Closing a
backend closes the sinks it handed out. Closing a mixer restores what it changed.

## What each platform actually gives you

|                                 | Linux                                                     | Windows                      | macOS                                              |
|---------------------------------|-----------------------------------------------------------|------------------------------|----------------------------------------------------|
| Output                          | libpulse (PulseAudio and PipeWire), and PipeWire natively | WASAPI                       | CoreAudio                                          |
| Capture                         | libpulse, PipeWire natively, and JavaSound everywhere     | **not yet**                  | **no** -- a bundle, a signature and a live session |
| Latency profiles honoured       | yes                                                       | **not yet** -- IAudioClient3 | **not yet**                                        |
| Real-time writing thread        | yes, through RealtimeKit                                  | **no**                       | **no**                                             |
| Volume the system applies       | yes                                                       | yes                          | **no** -- applied inside the audio unit            |
| A slider for each volume group  | yes                                                       | yes                          | **no**                                             |
| Stream identity                 | yes                                                       | yes                          | **no**                                             |
| Device selection and events     | yes                                                       | yes                          | yes                                                |
| Read and control other streams  | yes                                                       | yes                          | **no** -- no public API exists                     |
| Watch a stream's level          | yes                                                       | **not yet** -- see below     | **no**                                             |
| Move another stream to a device | yes                                                       | **no**                       | **no**                                             |
| Device volume, cards and ports  | yes                                                       | **no**                       | **no**                                             |
| Virtual devices                 | yes                                                       | **no**                       | **no**                                             |
| Record one application          | yes                                                       | **no**                       | **no**                                             |
| Publish a media session         | MPRIS                                                     | SMTC                         | MPNowPlayingInfoCenter                             |
| Read other media sessions       | MPRIS                                                     | not yet                      | **no** -- private API only                         |
| Repeat, shuffle and fullscreen  | yes, both directions                                      | **not yet**                  | **not yet**                                        |

The Windows meter is a toolchain gap rather than a platform one: Windows has
`IAudioMeterInformation`, and mingw-w64 declares the interface without its vtable
or its identifier, so the oracle cannot print either. Peak levels wait for a
toolchain that can, rather than for a GUID written from memory.

Ask the capability rather than reading this table at runtime. It is here to help
you decide what to build, not what to branch on.
