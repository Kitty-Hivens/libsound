# Windows by hand: the questions CI cannot answer

[docs/TESTING.md](TESTING.md) is the ten minute audible check and it is the
place to start. This page is the other half, for somebody with a real Windows
machine who is willing to spend longer. Four questions, what each one unblocks,
and the exact command where one exists.

**Why CI cannot answer them.** Wine reimplements the same interfaces with the
same vtable slots and the same interface identifiers, because otherwise real
Windows programs would not run on it, so it is a good oracle for the ABI and CI
uses it for exactly that on every push. It is a poor oracle for behaviour: it
answers `E_NOTIMPL` where Windows does the work, it has no lock screen, and its
audio endpoints are not devices. Everything below is behaviour, which is why a
person is still needed.

**You do not need a compiler.** The oracles in `tools/` answer ABI questions and
are cross compiled on Linux and run under wine already. What is wanted from this
machine is what wine cannot say.

## 1. The contract suites, against real devices

```
set LIBSOUND_REQUIRE=wasapi
gradlew.bat :libsound-audio:test
```

What it adds: the rules a consumer's audio and video clock depends on, asserted
against a real WASAPI implementation instead of wine's. Opening the device,
where the playhead is, what happens across a stop, whether a write returns
before the device took the bytes.

`LIBSOUND_REQUIRE=wasapi` is the important half of the command. Without it a
machine with no usable device skips the whole suite and prints green, which is
indistinguishable from a suite that ran. With it, a skip is a failed build.

What to send: the whole output, and whether the output device is USB, Bluetooth,
HDMI or built in. Bluetooth has its own latency behaviour and it matters which
one was in the run.

## 2. Per session events

Same run as above. Nothing extra to type.

`IAudioSessionControl::RegisterAudioSessionNotification` has never executed
anywhere: wine answers `E_NOTIMPL`, so the path is written and unproven. On real
hardware it either delivers events or it does not.

A sink in a volume group listens to its own session through the same call, which
is how an application hears that somebody moved its slider or muted it. The smoke
check opens such groups, and moves and mutes them itself. The other half needs a
hand: play through a sink with a `volumeGroup`, move its row in `sndvol`, press
the mute under it, and see whether `onVolumeChanged` and `onMutedChanged` report
it, and whether the slider stays under the pointer while it is dragged.

Four more things about the rows, for which wine is no witness:

- Turn the application down in the mixer and mute it, close every sink it has, and
  open one again without ending the program. Are both still as they were left? On
  wine they are.
- Does `setVolume` on a sink in no group make it quieter where the stream is not
  in the device's own format, such as 44.1 kHz on a device at 48? The capability
  `STREAM_VOLUME` on the open sink says whether Windows took the volume or the
  samples carry it.
- How do Settings, System, Sound, Volume mixer on Windows 11 draw an application
  with two volume groups: a row for each, with the names they were given, or one
  slider for the program?
- Does the smoke check print `somebody who moved the slider was heard at once:
  true`? A person who moves another application's slider during a hush is let have
  it then and there. Wine says false, because it sends no such event, and the
  slider is only left alone when the hush ends.

What to look for in the output: anything naming session notification, and any
`WARN` line at all. A run where the mixer suite passes and says nothing about
notifications is itself an answer worth sending.

## 3. Does the lock screen show the session, and do the media keys arrive?

```
gradlew.bat :libsound-session:sessionSmoke
```

It publishes a player, changes the track every twelve seconds so a widget has
something to follow, prints every command that reaches this process as it
arrives, and stops on Enter or after ninety seconds. It drives no other player,
changes no volume and writes nothing that outlives the run.

While it runs, open the lock screen with `Win`+`L`, and the volume flyout beside
the clock. Then press the media keys on the keyboard.

It asks six questions at the end and they are the point of it. The two that
matter most: whether the player appeared under its own name rather than as
`java` or `javaw.exe`, and which media keys reached the process. A key that did
nothing at all is the interesting answer.

What it unblocks: the SMTC row in the README stops saying that whether the lock
screen shows it needs a person. Everything else in that backend has executed
under wine, so this is the last unknown in it.

## 4. Does `IAudioSessionManager2` enumerate capture sessions?

**This is the one worth the most.** It decides whether Windows can list what is
recording at all, which is the whole Windows half of the capture work in
sections 6.2 and 11 of [docs/PLAN.md](PLAN.md).

`tools/wasapi-capture-probe.c` asks it. It needs a compiler once, and if that is
in the way, say so and a built copy can be sent instead:

```
x86_64-w64-mingw32-gcc -o wasapi-capture-probe.exe tools\wasapi-capture-probe.c -lole32 -loleaut32
wasapi-capture-probe.exe
```

It reads and prints. Nothing is opened, played, recorded or changed: a session
enumeration is a list of what other programs are doing, and this asks for the
list and puts it on the screen.

**Run it twice**, once with nothing recording and once with something recording,
a voice call or the Windows Voice Recorder. One run cannot tell an endpoint that
does not enumerate from a machine with nothing to enumerate, which is also why
it prints the render endpoint beside the capture one: the render side is known
to enumerate, so it is the control.

The ABI half of the same section is already answered and did not need this
machine. `tools/wasapi-oracle.c` prints the vtable slots of
`IAudioCaptureClient` and its interface identifier, and wine gives those
correctly because matching the ABI is what wine is for.

## 5. A GraalVM native image, and what the JDK needs on Windows

Each jar carries the reachability metadata a consumer's native image needs, and
the Windows shapes are already in it: the backends declare what they bind, and a
test renders the file from those declarations, so no Windows machine was needed
to write them down. What no machine here can do is build an image and run it.
`native-image` needs the Visual Studio build tools, and WASAPI needs an audio
endpoint, which no hosted runner has.

So this is the half that needs you, and it is the half that matters: an image is
the only place a missing shape shows up, because on the JVM every one of them
links. With [GraalVM](https://www.graalvm.org/downloads/) for JDK 25 and the
build tools installed:

```
set GRAALVM_HOME=C:\path\to\graalvm
gradlew.bat :libsound-audio:nativeCheck
gradlew.bat :libsound-session:nativeCheck
```

Each builds a check program as a native image and runs it. The programs play
silence, write only this process's own mixer row, and print a pass or a failure
per line, the way the smoke check above does.

A failure that names a leaf type, something like "Cannot perform upcall with
leaf type", is the finding this is for: it means the jar is missing an entry
that only a Windows run reveals. Send the whole transcript.

Worth one more run with the tracing agent, which records what the JDK itself
reaches on this platform:

```
gradlew.bat :libsound-audio:nativeAgentTest :libsound-session:nativeAgentTest
```

and then every `reachability-metadata.json` under `build/native-agent/`. Those
say what the JDK's own audio and WinRT code needs, which the library's
declarations cannot describe.

## What to send back

Whole terminal output rather than a summary, including anything that looks like
a stack trace. A run that fails is more useful than a run that passes, and the
output is exactly what is needed to fix it.

Your Windows version, and for anything involving a device, which kind it was.

If a suite skipped rather than ran, say so. A skip that nobody notices is the
failure mode this whole page exists to avoid.
