# Testing libsound by hand

One platform of the three cannot be verified by CI. GitHub's Windows runners
have no output device, so a sink cannot open there at all. Its macOS runners do
have one, which is why macOS is checked automatically and Windows is not.

That is what this page is for. It takes about ten minutes and needs no
knowledge of the library.

**What is already covered, so you know what you are adding.** CI runs this same
check on a Windows JVM under wine on every push, which proves the COM plumbing
-- the vtable slots, the interface identifiers, the calls themselves. What it
cannot prove is anything about real hardware: whether sound comes out, what the
latency feels like, how a Bluetooth or HDMI device behaves, and what the row
actually looks like in the real volume mixer. Those are the questions below, and
they are the reason a person is still needed.

`WasapiSinkContractTest` -- the eleven rules a consumer's audio/video clock
depends on -- runs there too, started through the JUnit launcher because Gradle
cannot run on that JVM. It went unexecuted for a while on the assumption that it
needed a Windows machine, which turned out to be false: the Windows JVM was
already there, and so was the launcher.

There is a second page for somebody willing to go further:
[docs/TESTING-WINDOWS.md](TESTING-WINDOWS.md) collects the questions CI cannot
answer at all, with what each one unblocks. This page is the ten minute version
and stands on its own.

## What you need

- **A JDK, version 22 or newer.** [Temurin](https://adoptium.net/) is the usual
  choice. Check with `java -version`. Anything below 22 will not start, because
  the library uses a Java feature that did not exist before it.
- **Working speakers or headphones**, with the volume up. Part of the check is
  whether you can hear a tone.
- **Git**, or the repository downloaded as a zip.

Nothing is installed system-wide and nothing is left behind. The check plays a
tone through the normal output device and changes its own volume only. It never
touches the volume of anything else that happens to be playing.

## Running it

```
git clone https://github.com/Kitty-Hivens/libsound
cd libsound
gradlew.bat smoke
```

On macOS or Linux the last line is `./gradlew smoke`.

The first run downloads Gradle and takes a few minutes. Later runs are quick.

The check pauses once and asks you to open the system volume mixer before the
tone starts:

- **Windows** -- press `Win`+`R`, type `sndvol`, press Enter. The window is
  titled "Volume Mixer" and shows one column per application that is playing.
- **macOS** -- there is no per-application mixer in the OS at all, so skip that
  part and answer "n/a" for the questions about it.

Press Enter when it is open, and watch it while the tone plays.

## What to report

Copy the whole output of the run. Then answer the five questions it asks, which
are the ones no automatic check can answer:

1. **Did you hear the tone?** A steady, clean 440 Hz note for about three
   seconds. Note it if it was distorted, stuttering, clicking, or wrong in pitch.
2. **Did a row named `libsound smoke check` appear in the mixer?** The name and
   the icon are half of why this library exists, so a row labelled `Java` or
   `javaw.exe` is a defect worth reporting even though sound came out.
3. **Did the tone get quieter, and did the mixer's slider move with it?** The
   volume must be applied by the system, not by us quietly scaling the samples:
   if you hear the change but the slider stays where it was, that is the defect.
4. **Was it silent while the check said it was stopping?** Two seconds of true
   silence. A tone that keeps playing, or a click at either end, is a defect.
5. **Did the list of other applications match the system mixer?** The check
   prints every application the system says is playing. Compare it with the
   mixer window: the same applications should be there, under names you
   recognise. A row that is blank, or named `javaw`, where the mixer shows a
   real name is a defect even though the list is not empty. This part only
   reads -- it never changes anybody else's volume.

Also worth reporting even though nothing asks:

- Anything printed that looks like a stack trace or a `WARN` line.
- How long the whole thing took, if it felt slow to start playing.
- Your Windows version and whether the output device is USB, Bluetooth, HDMI or
  built-in. Bluetooth in particular has its own latency behaviour and it is
  useful to know which one was in the run.

The last line prints `N passed, M failed`. **A run that fails is still a useful
run** -- it is more useful than a passing one, and the output is exactly what is
needed to fix it. Please send it either way.

## Suites that do not run unless you ask for them

Four of them, and all four are about not doing something to your machine
without being asked.

**The JavaSound capture suite records whatever the JVM calls the default
input**, which on an ordinary machine is a microphone in a room. It is skipped
unless a run names it:

```
LIBSOUND_REQUIRE=javasound-capture ./gradlew test
```

CI names it, because a container's default input is a null sink's monitor and
there is nothing there to overhear.

**The libpulse capture suites record a monitor** rather than a microphone, for
the same reason: a monitor is what the machine is playing, which the suite put
there itself. `LIBSOUND_CAPTURE_DEVICE=<source name>` points them at a real
input for a run that means to exercise one, and `pactl list short sources`
lists the names.

**The native PipeWire capture cases record the graph's default input**, which
is the microphone again, so they are skipped unless a run names them, the way
the JavaSound suite is:

```
LIBSOUND_REQUIRE=pipewire-capture ./gradlew test
```

**The real-time suite needs RealtimeKit**, which most desktops have and no
hosted runner does. It skips where the service is absent and fails loudly where
a run named it:

```
LIBSOUND_REQUIRE=rtkit ./gradlew test
```

Worth running on a machine with the service, because what it asserts is the
kernel's own answer read back out of `/proc` rather than the daemon's reply.

## Do not run the suite against a machine you are using

Run it against a sound server of its own, not the one your desktop is on. The
suite creates and removes devices a dozen times over, moves streams between
them, and asks for channel layouts a real card may not carry. A session manager
reacts to all three, and what it does about them is not this library's to
predict.

A full run against a live desktop graph has broken the audio on that desktop.
What exactly it broke was never established, which is the point rather than a
missing detail: nothing in the suite writes to a card, so there was no single
call to find, and the search went through a card profile that turned out to
have been the owner's deliberate choice all along. A tool that disturbs a
running system in ways nobody can attribute afterwards is a tool to keep off
running systems.

On Linux that means a second server with no device monitor in it, so it cannot
see a card at all:

```
export XDG_RUNTIME_DIR=/run/user/$(id -u)/libsound-test
mkdir -p "$XDG_RUNTIME_DIR" && chmod 700 "$XDG_RUNTIME_DIR"
pipewire &
wireplumber -p libsound-test &      # a profile with hardware.audio disabled
pipewire-pulse &
pactl load-module module-null-sink sink_name=libsound_test
# An input as well, for the capture suites: a monitor is not offered as the
# graph's default source, and a suite that asks for the default input on a graph
# that has none fails rather than recording silence.
pactl load-module module-null-sink media.class=Audio/Source/Virtual sink_name=libsound_test_input
```

Two details are load-bearing. `XDG_RUNTIME_DIR` rather than only
`PIPEWIRE_RUNTIME_DIR`, because pipewire-pulse takes its socket path from the
first and ignores the second, and a daemon that cannot bind leaves every client
on the machine's own server. And the path has to be short: a unix socket is
capped at 108 bytes, and a longer one fails to bind with the same result.

The CI rows do this by having nothing else on the runner. A desktop does not
have that luxury.

## The card profile check, which needs a card

`PulseDeviceControlTest` has one case no CI row can run: switching a card to
another profile and asserting the mixer puts it back when it closes. Every
runner's only device is a null sink, which belongs to no card, so the case skips
there and the obligation it covers goes unexercised.

It runs by itself on a machine with real hardware. If you have one, `./gradlew
:libsound-audio:test --tests '*PulseDeviceControlTest*'` exercises it, and what
matters is the state afterwards: `pactl list cards` should show the same active
profile it showed before. Please report it if it does not, and say which profile
it was on and which one it ended up on.

## The media session, which needs a desktop

```
./gradlew sessionSmoke
```

It publishes a session, changes what it is playing so a widget has something to
follow, and prints every media key that reaches the process. What a suite can
prove is that the message is well formed -- the MPRIS suites assert through
`gdbus` and `playerctl` rather than through our own marshalling, and the macOS
suite checks that the runtime accepts every message the backend sends. Whether a
shell drew any of it, and whether a key press arrives, is what this run is for.

The last part of it is the half no runner can reach. The check closes the
session and stays up, and asks you to press the media keys again. Nothing should
answer, the player should be gone from the widget, and the run should still be
there when the wait ends. A suite cannot set that up: one that closes a session
takes the process with it a moment later, and no runner has a keyboard. On macOS
it is also the pointed version of the question, because what the command centre
was holding is a block that lived in memory the close has just released.

## The GraalVM metadata, and how to record it again

Each published jar carries its own reachability metadata under
`src/main/resources/META-INF/native-image/dev.hivens/<artifact>/`. It is not
optional decoration: every downcall in this library is linked from a descriptor
built at runtime, so a native image's static analysis can infer none of them, and
a shape the metadata is missing aborts the call that needs it in a consumer's
binary while working perfectly on the JVM.

Four tasks, and two of them answer different questions:

```
./gradlew :libsound-audio:nativeAgentRun      # the check program, recorded
./gradlew :libsound-audio:nativeAgentTest     # this module's suites, recorded
./gradlew :libsound-audio:nativeCheckBuild    # the check program as an image
./gradlew :libsound-audio:nativeCheck         # that image, run
```

`:libsound-session:nativeCheck` is the session's, and
`:libsound-session:dbusNativeCheck` is the bus module's, whose check program
lives in the session module because the bus module has no test source set.

The agent tasks record and the check tasks prove: on the JVM every shape links,
so an image is the only place a gap shows up. Both halves need `GRAALVM_HOME`, or
a GraalVM as `JAVA_HOME`.

**Recording is a run against a server, so it goes against a server of its own.**
The section above applies in full, and with one addition: give the run its own
`XDG_STATE_HOME` as well, or the session manager writes the defaults it decides
on into the ones your desktop is using. The recording run plays silence rather
than a tone and touches no row but its own, and the suites it also runs are the
ones that create and remove devices.

Then merge what the agent wrote into the jars:

```
tools/native-metadata/merge.py \
    --jar libsound-audio/build/libs/libsound-audio-<version>.jar \
    --agent libsound-audio/build/native-agent/libsound-audio-check \
    --agent libsound-audio/build/native-agent/libsound-audio-suites \
    --javasound \
    --out libsound-audio/src/main/resources/META-INF/native-image/dev.hivens/libsound-audio/reachability-metadata.json
```

The agent records the harness as well as the library, so the merge keeps what the
jar is answerable for: types the jar itself contains, every downcall shape, the
upcalls whose target is in that jar, and for the audio module the JDK entries the
JavaSound fallback needs, each behind a condition so a consumer that never
reaches the fallback never pulls in the JDK's audio stack. Two jars recording the
same shape both keep it, deliberately: a shape is erased to its parameter kinds,
so the common ones belong to several modules at once, and handing each to one jar
would make every image depend on another jar's file.

**macOS and Windows are recorded and not yet checked.** The CoreAudio, SMTC and
now-playing shapes can only be recorded on those platforms. A workflow of its
own, `native-metadata.yml`, runs the agent on a macOS runner and uploads what it
recorded as `native-agent-macos`, which is what `merge.py` takes as its `--agent`
argument. It runs on demand and once a month rather than on every push: a
recording is wanted when the surface changes, a macOS runner costs ten times what
a Linux one does, and a third macOS job in CI was not always granted a runner,
which starved the row that tests the CoreAudio backend for real. Windows has no row at all for
it: `native-image` needs MSVC, which the wine row has not got, and a Windows
machine running the tasks above is what will produce it. Until each lands, those
jars describe the Linux calls and nothing more, and an image on those platforms
is untested rather than known broken.

## How long the session takes to answer

```
./gradlew :libsound-session:classes
tools/mpris-latency/run.sh
```

A suite says the message was well formed. It says nothing about when it left,
and that is the half a person feels: a session that answers in a hundred
milliseconds and one that answers in one are both correct, and only one of them
is a player somebody wants on their desktop.

The stand starts a bus of its own, publishes into it, watches the signals arrive
through `dbus-monitor` and prints what each path cost. Nothing reaches the
machine's own bus, so it is safe to run while you are using the desktop.

Worth running before and after anything in `libsound-dbus` or
`libsound-session`. The numbers to compare against, on the loop that waits on
the bus rather than on a clock: about a millisecond from `publish` to the signal
reaching another client, about a millisecond for one command, and tens of
milliseconds for `players()` with three players on the bus. Tens of milliseconds
for a single publish means the wait fell back to its timed form, and that is the
finding.

## If it will not start at all

- `error: invalid source release: 22` or similar means the JDK is too old.
  `java -version` will say which one is being used.
- `UnsatisfiedLinkError`, or a message about native access, means the JVM
  refused a native call. Send the whole message: that is a real finding.
- If it prints `no backend at all` and exits, send that too, along with what the
  Windows sound settings show as the output device.
