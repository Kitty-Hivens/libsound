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

## 5. The GraalVM metadata for WASAPI and SMTC

Each jar carries the reachability metadata a consumer's native image needs, and
every downcall in this library is linked from a descriptor built at runtime, so
nothing in it can be inferred by an image's static analysis: a shape the metadata
is missing aborts the call that needs it in a consumer's binary while working on
the JVM. The Linux shapes are recorded and checked on every push. The Windows
ones cannot be: `native-image` needs MSVC, which the wine row has not got, and
WASAPI needs an endpoint, which no hosted runner has.

So this machine is what records them. It needs
[GraalVM](https://www.graalvm.org/downloads/) for JDK 25 rather than an ordinary
JDK, because the tracing agent ships with that and with nothing else:

```
set GRAALVM_HOME=C:\path\to\graalvm
gradlew.bat :libsound-audio:nativeAgentRun :libsound-session:nativeAgentRun
gradlew.bat :libsound-audio:nativeAgentTest :libsound-session:nativeAgentTest
```

The check programs play silence and write only this process's own mixer row, and
the suites are the ones the other pages already describe.

What to send back is every `reachability-metadata.json` written under
`build/native-agent/`. Those files are the input to
`tools/native-metadata/merge.py`, which is what puts the shapes into the jars.

The image half needs the same machine and the Visual Studio build tools, and is
worth having once the metadata is in: `gradlew.bat :libsound-audio:nativeCheck`
builds the check program as an image and runs it, which is where a missing shape
becomes a failure instead of a surprise.

## What to send back

Whole terminal output rather than a summary, including anything that looks like
a stack trace. A run that fails is more useful than a run that passes, and the
output is exactly what is needed to fix it.

Your Windows version, and for anything involving a device, which kind it was.

If a suite skipped rather than ran, say so. A skip that nobody notices is the
failure mode this whole page exists to avoid.
