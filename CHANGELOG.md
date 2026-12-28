# Changelog

All notable changes to libsound will be documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

## [Unreleased]

### Fixed
- The processing sinks round to the nearest step of an integer encoding. They cut
  towards zero, which silenced whatever was within a step of silence and took a
  step off every sample once a `LimiterSink` had held anything down, long after it
  let go.
- `BiquadSink` comes to rest in silence. Its feedback ended on a number too small
  to be normal and stayed there, and a processor may take many times longer over
  each of those for as long as the silence lasts.

## [0.5.0] - 2026-12-28

### Added
- `VolumeGroup`, for an application with a volume for its music and another for
  its interface sounds. `SinkConfig.volumeGroup` puts a sink under a slider of
  its own in the system's mixer, on both Linux backends and on Windows. The
  sinks of a group share the volume, and a person moving the slider in the mixer
  is heard: `AudioSink.onVolumeChanged` reports it and `volume` answers with it.
  `Capability.VOLUME_GROUPS` says where the group is a slider, and the sharing
  itself is on every backend.
- A mute on every sink, in a group or not: `AudioSink.setMuted`, `isMuted` and
  `onMutedChanged`. It leaves the volume alone and holds over a reopen. In a group
  it is the mute beside the slider in the system's mixer, heard when a person
  presses it, and sent only once somebody has set one, so a group a person has
  muted stays muted.

  A sink in no group is silenced in its samples on both Linux backends, and the
  server is told nothing. PulseAudio and WirePlumber up to 0.5.14 remember a mute
  by the role of the stream before they look at the application, so one that was
  sent would start the next player of anybody's music silent. On Windows its own
  stream is turned down, because the mute there is that of the whole application.
  A mute a person sets on such a stream in the mixer is neither undone nor
  reported.

  All four new methods of `AudioSink` have a default body, so an implementation
  of it still compiles, and one that wraps another sink has to pass them on. The
  decorator suite asks for that, the contract suite asks for a mute that works,
  and `FakeAudioSink` has `moveSlider` and `pressMute` for a test of what an
  application does about a person at the mixer.
- `VolumeMixer.hush`, which turns other applications' streams down for a while and
  gives them back, all music on the desktop while a video plays for one. By a
  predicate over the streams or by a `MediaRole`, to silence or to a factor of
  what each is at, and by a `Fade` with a number of steps to choose. The returned
  `Hush` gives everything back when it is closed. Players that start meanwhile are
  turned down as well. A person who touches a stream keeps what they set, and the
  hush leaves that application alone from there. The sinks of the application
  itself are turned down in their samples, where the sliders of its volume groups
  do not hear of it. One that names no role is music, so a player whose video is
  to be heard over a hush of the music has to say `MediaRole.VIDEO`. On both Linux
  mixers and on Windows, where no stream says what it is for, so a role finds
  nobody there. Both methods have a default body that does nothing.
- `AudioStream.mediaRole` is known on Linux for a sink in a volume group too. Such
  a sink goes to the server without its role, because of what a server does by it,
  and tells it to the mixers of this library under a name of their own.
- `PcmRingBuffer.finish`, for a producer that has stopped for good. The ring takes
  nothing more in and `readFully` goes on for as long as what is buffered can fill
  it, where `close` frees a reader at once whatever the ring holds. A recording on
  PipeWire that the server ends hands out what was captured before it throws.

### Fixed
- A libpulse sink or source that was never given a volume leaves the slider in
  the desktop's mixer alone. Every `open` sent the default of 1.0 as though it
  had been asked for, so a person who had turned an application down found it at
  full again on the next stream, and the server remembered the full one. A
  volume that was set is still sent at every open.
- `setVolume` on the JavaSound fallback works for every shape and for capture.
  It went through the JDK's own gain, which exists for output of eight or
  sixteen bits in one or two channels and nowhere else. A capture line never has
  one, so a source turned down to nothing went on handing back the room at full
  level while `volume()` answered zero, and that fallback is the only capture on
  Windows and macOS. The volume is applied to the samples here now, and zero is
  silence rather than 80 dB down.
- Recording one application never turns into recording the microphone. With
  WirePlumber 0.5 a stream that could not be linked to was traded for the default
  input: one that had ended before the open, on the libpulse backend, and one
  playing encoded audio, on the native one. The recording is refused now, or its
  read throws `AudioException`. A level meter is a recording of the same kind and
  follows the same rule. PulseAudio and WirePlumber 0.4 refused already.
- A stream on PipeWire that the server has ended fails its reads and writes. A
  parked call waited for ever where the application being recorded had quit or
  the daemon had restarted. It throws `AudioException` with the server's reason,
  as the libpulse backend does. A sink or a source can be opened again, but for a
  recording of one application, whose stream is gone for good. `writableFrames`
  offers room so that a consumer that asks before it writes meets the exception
  too, and an `open` whose stream the server ends throws at once and with the
  reason, where it took three seconds to say that the stream had not connected.
- Recording an application on PipeWire the moment it starts to play is not
  refused. `VolumeMixer` learns of a stream over one connection and the backend
  checks it on another, and where that one was behind, the open answered that the
  stream was not playing any more. It asks the server before it says so now.
- Capture over libpulse has its volume before it starts, so the first fragments
  are at the level asked for.
- An application that changes its stream while `VolumeMixer.setVolume` or `setMuted`
  has turned it down is given its volume back, on all three mixers. The server hands
  what was set to the next stream, and the restore looked for the one that had
  ended, so a browser that went on to its next clip stayed quiet for good. An
  application with no stream open at the time gets it back with its next one, for as
  long as the mixer is open.
- `VolumeMixer.restoreAll` and `close` leave a stream where somebody else has put it
  since. A slider a person had moved in the meantime jumped back up.
- An application that has stopped answering no longer holds up the Linux mixers. A
  change of the volume of a frozen program took everything sent after it with it,
  so the volumes of all the others stayed where they were until it went on. What
  is owed to such a program itself is sent again before the mixer closes.
- `VolumeMixer.restoreAll` and `close` put a volume back channel by channel, on
  both Linux mixers. One number was recorded, the loudest channel held to 100
  percent, so a balance came back level and an application raised above 100 came
  back at 100, and the server remembered that.
- The libpulse mixer puts a device back to the volume, the mute and the port it
  had when they were changed. It put back what it had seen when it was opened, so
  speakers somebody had turned down since came back loud.
- A volume and a mute go back on the port they were found on, and on no other, on
  the libpulse mixer. Headphones turned down after `setDevicePort` had chosen them
  stayed that way, because by then the port was the speakers again. A value found
  on a port that is not in use at the restore is kept for a later one, and nothing
  is played through that port to reach it.
- A volume changed before `setCardProfile` is not lost when the libpulse mixer
  closes. On PipeWire the devices of a profile come back a moment after the
  profile does, and the restore asked before they were there. It waits for them,
  up to three seconds.
- A restore the server refused is logged and tried again by the next
  `restoreAll`, on both Linux mixers. A headset that was off at that moment kept
  the lowered volume for good.
- A device made by `createVirtualSink` or `combineSinks` on the native mixer has
  its volume and its mute put back before it is removed. The session manager
  remembers both by the device's name, so a bus that was turned down or muted at
  the end of one run came up quiet or silent in the next, and so did another
  program's device of that name. A later `restoreAll` could also change the volume
  of such a device, which this process had never touched.
- An application turned down the moment it appears does not go silent at the next
  `restoreAll` on the libpulse mixer. pipewire-pulse lists a stream before it knows
  the volume, and the zero it answers until then was recorded as the volume to go
  back to.
- The libpulse mixer takes away only devices of its own. pipewire-pulse gives the
  number of a module that is gone to the next one that is loaded, so a virtual
  sink somebody had removed cost somebody else theirs at the next `restoreAll` or
  `close`. A `removeVirtualSink` the server did not carry out is tried again too.
- A volume changed while `restoreAll` runs can no longer take the place of the
  value to be restored, on the native mixer, and neither can a card profile on
  the libpulse one. On both, a change still waiting its turn when the mixer closes
  is refused. It was made after everything had been put back, and an application
  lowered by a fade stayed low for good. `createVirtualSink` on the libpulse one
  answers null then, where it left a device behind that nobody would remove.
- `VolumeMixer.moveTo` on the native mixer answers false for a device that is not
  there or only records. It answered true, and the stream went to the default
  device. The same goes for a recording and a device that plays as well, and for a
  stream that asks not to be moved, which stayed where it was. A recording of one
  application is such a stream, and one that had been moved could be ended by the
  device of that move going away.
- `createVirtualSink` and `combineSinks` answer null for a name that is taken, on
  both Linux mixers. They handed back an id that could reach somebody else's
  device. On PulseAudio the same goes for a name the server would change.
  `combineSinks` on the native mixer also answers null when one of its devices is
  not there, where it left it out in silence.
- The volume and the mute of a device made by `createVirtualSink` on the native
  mixer are heard by whoever records it. They showed in every mixer and changed
  nothing. A recording of a bus that was turned down gets quieter by that much.
- `setDefaultDevice` on the native mixer works for a device with a quote or a
  backslash in its name.
- After the sound server goes, the native backend and mixer list nothing instead
  of their last state, and the mixer reports its rows as gone. A change under way
  answers false and `createVirtualSink` null right then, where they waited two
  and five seconds. There is no reconnect, so both have to be opened again.
- The default device comes first in the device lists on libpulse, WASAPI and
  CoreAudio, as `AudioBackend` says.
- A desktop learns when a player starts or stops listening for commands.
  `CanControl` and the player's other `Can` properties answer whether a handler is
  registered, and a desktop has usually asked before `open` returns, so Plasma
  and Quickshell could keep every button dead for the life of the player, and
  GNOME could leave the player out. The first handler and the last one to go now
  announce what changed, and the guide registers the handler before the first
  state.
- A desktop that reads a player while it publishes no longer goes back to the
  state before. An answer built from the old state could leave after the signal
  with the new one, and since a publish sends only what differs, the widget could
  show a stopped player with no title until the next track.
- A property the desktop set is in the next publish even where the player kept
  its old value. A player that answered a request for full volume with the level
  it already had sent nothing, and the slider stayed where it had been dragged.
- `SessionReader` no longer starts a player that is not running. The bus launches
  the owner of a name that has a service file, so `control` on a player that had
  been closed brought it back and answered true. It answers false now.
- Setting `Fullscreen` on a player with no handler registered is refused. It was
  answered with success and went nowhere.
- The Windows mixer lets go of a session whose last stream has closed, and
  reports it as gone. An application that quit stayed in the list as though it
  were paused, for as long as the mixer was open.
- The Windows mixer announces every session that appears. Of two that came
  together it reported one, and nothing at all before the list had been read once.
  A volume it could not put back is logged and tried again by the next
  `restoreAll`.
- A sink of `U8` samples on PipeWire and on macOS is silent while there is nothing
  to play. A gap was filled with zeros, which in unsigned samples is the lowest
  value there is, so the sink put out a full offset from the moment it opened
  until the first write, and again whenever it ran dry.
- Every sink on Windows has a volume of its own. They all wrote to the one Windows
  keeps for the application, which is its row in the mixer: setting one stream's
  volume set them all, and a stream that opened put the row back to full, whatever
  a person had left it at. `setVolume` and `setMuted` of a sink in no volume group
  reach that stream alone now. The application is still one row, which covers all
  of these sinks, and none of them moves it. An application whose own slider is to
  be the one in the mixer gives its sinks a `volumeGroup`.
- Closing a sink or a source from another thread while it opens no longer leaves
  a stream behind that nobody can end, and for a source that is an open
  microphone. PulseAudio, Windows, macOS and the JavaSound fallback had it. On
  PipeWire the open could throw `IllegalStateException` instead, and on PulseAudio
  it could return as though there were a stream. An `open` that a close overtakes
  throws `AudioException`, as it promises.

### Changed
- The documentation of `Capability.STREAM_VOLUME` says that the system applies the
  volume, and no longer that the mixer shows it. That is `VOLUME_GROUPS`. On native
  PipeWire since 0.4.2, and on Windows now, the volume of a sink in no group stands
  behind the slider of the mixer.
- The documentation of `LatencyProfile` says what a short profile costs the rest
  of the desktop. PipeWire runs a device at the shortest quantum any running
  stream asks for, so `LOW` and `LOWEST` shorten it for every application playing
  there, where the text said they could not. `AudioStream.volume` is documented
  as the linear amplitude it is, with the conversion to the number a Linux mixer
  shows.
- `volumeGroup` is a new field at the end of `SinkConfig`, a data class, so its
  generated constructor and `copy` change. A caller using named arguments needs
  no change to its source but does need recompiling: Kotlin code built against
  0.4.2 that constructs or copies a `SinkConfig` fails with `NoSuchMethodError`
  against this release.

## [0.4.2] - 2026-12-27

### Fixed
- A stream on PipeWire plays at the volume its sink was given before `open`. It
  played at full, or at the volume the session manager remembered for the
  application, while `volume()` answered with the one asked for. `open` sent the
  volume before the node had described its controls, and libpipewire drops a
  control it does not know yet and leaves a warning in the journal. Where it did
  arrive, WirePlumber wrote the remembered volume over it. The volume is now
  sent when the stream first runs, which is after both and before the first
  period is played. It is sent once for an open, so a volume set from outside
  later stays, over a pause as well. The capture side had the same fault and
  the same mending.

  The volume a desktop's mixer keeps for the application is a separate one on
  this backend and the two multiply, which has not changed. An application whose
  volume was lost until now can therefore come out quieter than its own number,
  by what its row in the mixer says.

## [0.4.1] - 2026-12-23

### Fixed
- An unwrapped JVM on NixOS reaches libdbus, libpulse and libpipewire. Each was
  opened by name alone, which is a `dlopen` that searches only what the dynamic
  linker knows, and NixOS has no system library directory and no cache its
  glibc reads, so a plain jar there had no bus, no sound server and fell to
  JavaSound. They are now opened through `dev.hivens:solibfinder`, which asks by
  name first and, where that finds nothing, tries the library's property
  (`dev.hivens.libdbus`, `dev.hivens.libpulse`, `dev.hivens.libpipewire`),
  `java.library.path`, `NIX_LD_LIBRARY_PATH` and the copy other processes of
  the same user have mapped, when nobody else can write to it. Nothing changes
  where the name already worked. solibfinder 0.1.2 is a new runtime dependency
  of `libsound-audio` and `libsound-dbus`, and
  `libsound-core` stays without one.

  The line logged when a library is found nowhere now comes from solibfinder at
  info, and names the property that would point at it. For libdbus that is new,
  where nothing above debug said so before.
  `DBusAbi.LIB_CANDIDATES` is gone, as nothing reads it.
- The `libsound-dbus` and `libsound-session` jars carry their
  `native-image.properties`. 0.4.0 shipped it in `libsound-audio` only, though
  both modules close shared arenas as well. An image built from
  `libsound-session` without `libsound-audio` on its classpath was therefore
  built without `SharedArenaSupport`, which GraalVM before JDK 25 leaves off,
  and a `close()` there could not release its arena.

## [0.4.0] - 2026-12-18

### Added
- GraalVM native-image metadata in the jars, under
  `META-INF/native-image/dev.hivens/<artifact>/reachability-metadata.json`:
  every downcall shape each module links, every method it hands the platform a
  pointer to, and the JDK entries the JavaSound fallback needs, the last behind
  a condition so a consumer that never reaches the fallback never pulls the
  JDK's audio stack into its image. `native-image.properties` beside each,
  enabling `SharedArenaSupport`, because `close()` here releases shared arenas.

  It is not optional for this library. Every downcall is linked from a
  descriptor built at runtime, which is what makes one handle serve every
  function of a shape, and every callback is found by name, so an image's
  analysis can infer none of it: a shape or a method the file is missing aborts
  the call that needs it in a consumer's binary, on a path that works on the
  JVM.

  The files are rendered from the code rather than recorded from a run. Each
  module declares what it binds, the backends bind from those same
  declarations, and a test renders the file and fails when the committed one
  differs, with guards beside it: no stub is built outside a declared target,
  no handle is linked outside the loaders, and every target is a public method
  of the signature it is declared at. So the jars carry what a module can call
  rather than what one machine happened to reach, which is how the Windows and
  macOS shapes got in without a Windows or a macOS machine.

  CI then builds the check programs as images on Linux on every push and runs
  them, because on the JVM every shape links and an image is the only place a
  gap appears: the native PipeWire path, libpulse, both mixers, the fallback,
  MPRIS and the bus. It found two while this was written. No image has been
  built on macOS or Windows yet.
- `nativeAgentRun`, `nativeAgentTest`, `nativeCheckBuild` and `nativeCheck` on
  the modules that reach a platform library. The agent tasks are what the JDK
  side still needs, since nothing in this code can describe what the JDK's own
  audio stack reaches through JNI, and `tools/native-metadata/merge.py` filters
  a recording down to those entries.

### Changed
- Kotlin 2.5.0, and what its new unused return value checker found. The checker
  is on for the published code and off for the suites and the fixtures, which is
  what the Kotlin documentation's own example does: a test calls a thing to see
  that it does not throw and has no use for what came back.

  The cleanup paths say `ignoringFailure` now where they said `runCatching` and
  threw the `Result` away. The two read as the same thing and are not: a `Result`
  nobody looks at is also what a forgotten answer looks like, which is the whole
  point of the checker, and one word says the intent that a hundred and thirty
  discarded `Result`s only implied. One per module rather than one shared, for
  the reason the bus module exists at all.

  Two things the checker found that were not spelling. A CoreAudio helper asked
  its caller for a status code and dropped it, so it now asks for nothing and the
  install path counts for itself. And a reader created an empty bucket with
  `getOrPut` for the value it threw away, which now says what it means.

### Fixed
- The JavaSound fallback opens a line in a native image. The JDK's audio code
  reads `conf/sound.properties` out of `java.home` and raises an `Error` when
  that property is unset, which is the state an image starts in, so the one
  backend whose purpose is to always work failed at the first `open` with a
  message about `java.home`. `JavaSoundBackend` now sets the property when
  nothing else has, to empty rather than to an invented path: the JDK then looks
  for a file that is not there and carries on with its defaults.

## [0.3.0] - 2026-12-02

### Added
- `SinkConfig.mediaName` and `SourceConfig.mediaName`: what the stream is
  playing, or what the microphone is open for. That is the second line of a
  mixer row, and of the row a desktop's privacy indicator draws. The reading
  side has carried it as `AudioStream.mediaName` since the mixer existed and
  nothing could set it on a stream of our own, so both lines of our own row came
  from `applicationName` and a mixer drew the same word twice.

  Carrying it on the libpulse path took both halves of one fix. Setting the
  property is not enough, because `pa_stream_new_with_proplist` writes its name
  argument over `media.name` rather than beside it: a stream that carries a
  media name therefore passes no stream name at all. A stream given neither
  comes back null with an invalid argument, so the two are a choice and not an
  option.

  Both Linux paths send it. Windows drops it, because the place its mixer
  reserves is the application and what is playing belongs to the transport
  controls that `libsound-session` publishes. The two backends with no stream
  identity at all drop it with the rest, and `Capability.STREAM_IDENTITY` now
  describes a bundle whose parts a platform carries where it has somewhere to
  put them.

  Fixed for the life of the stream. A consumer that changes track without
  reopening has nothing here to update yet, which is a gap rather than a
  decision.

  New fields on two data classes, placed after `iconName`, so the generated
  constructors, `copy` and the `componentN` functions after it all change. A
  caller using named arguments, which is every example in the guide, needs no
  change to its source but does need recompiling: code built against 0.2.0 that
  constructs or copies either config fails with `NoSuchMethodError` against
  this release. That is why this is 0.3.0 and not a patch.
- `BufferLimits`, the range a caller's own buffer depth is held to, and
  `effectiveBufferNanos` on `SinkConfig` and `SourceConfig`, which is the number
  a backend actually uses.
- `-Dlibsound.mixer=pulse|pipewire|wasapi`, which opens that mixer and no
  other, the way `-Dlibsound.backend` pins a backend. The native PipeWire
  mixer's capabilities are a subset of the libpulse one's, and the libpulse one
  opens wherever `pipewire-pulse` is installed, so the ordinary selection could
  never reach the native mixer on a desktop. A pinned mixer that is not
  available answers null rather than falling back, a pin wins over a set of
  needs with the disagreement logged, and a name that is not one of the three
  throws `IllegalArgumentException`.
- `PullPump.failure`, which says why a pump stopped when the source did not end
  the stream. `isEnded` alone answered the same for a track that finished and a
  pump whose thread had died, so a player moving to the next track on it moved
  on from a failure as well. Null after a clean end, and otherwise whatever the
  loop could not get past: an interrupt of its thread, or what the sink's write
  or the source's read threw.

### Changed
- The Windows mixer sets a session's volume or mute without walking the
  session list. Each call walked it twice, once to record the value about to be
  replaced and once to find the session to write to, and every walk is the
  default endpoint, the session manager, the enumerator and a chain of interface
  queries per session. A slider drag made one such call per movement. A setter
  now goes through the reference the mixer already holds to keep the session's
  events coming, reads the value it replaces off the same interface it writes
  through, and walks only for an id it holds no reference to, which is one no
  walk has listed yet or one whose events could not be registered. That
  reference is given up under the same lock a setter holds, so a session cannot
  be released in the middle of a write. The descriptors of the calls a setter
  makes, and of `QueryInterface` and `Release` everywhere, are built once
  rather than at every call.
- `SessionReader.players()` on MPRIS serves the players it already follows and
  asks each one only for its player interface, which is where the properties
  the specification leaves out of change signals live: the position above all.
  It used to read both interfaces of every player and ask the bus who owned
  each name, three round trips a player for state the reader already held. The
  root interface is now read once, when a player is first seen, along with the
  owner of its name, and every change the player sends while that first read is
  out is laid over the answer. Once every player is known, a listing of three is
  four round trips where it was ten. A player seen for the first time still
  costs three, once.

  Every player is asked at once, so a listing waits for the slowest reply
  rather than the sum of them, and players that take a call and never answer
  cost one reply timeout between them rather than one each. With two of them
  on the bus a listing took one timeout.

  A bus name that changes hands is now reported as the old player going and the
  new one appearing. Held as one row it would have gone on describing the
  application that left.
- The libpulse mixer answers a stream event by reading that one stream, and
  answers a burst of them once. Every event used to list every stream on the
  machine in both directions to find the one it was about, two round trips each
  on a single-threaded dispatcher, so somebody else dragging a slider cost a
  full enumeration per pointer frame. Measured on twenty separate changes: 40
  round trips before, 20 now. Events that pile up while one batch is answered
  are reduced together, so a stream changed many times is read once: a burst the
  server delivered as two events cost 4 round trips before and 1 now. A test
  holds the mixer to at most one round trip per event it takes. Setters that
  record the value they replace read the one stream as well, rather than the
  whole list.
- A function found at runtime is no longer linked on every call. A method on a
  PipeWire proxy and a method on a COM interface are both a pointer read out of
  a table, and each call linked a downcall handle for that address, which cost
  1363 bytes a call on JDK 22 even with the JDK keeping the native stub. The
  PipeWire proxy methods now go through a handle linked once per shape that
  takes the address as its first argument, and allocate nothing. The WASAPI
  sink binds the five calls its write loop and its position and latency reads
  make when the stream opens, so a write is no longer three links per chunk.
  Every other COM call in `libsound-audio` binds out of a cache kept by shape
  and address, at 360 bytes against 1363, and the mixer links the three
  kernel32 functions it runs for every session once instead of on every walk.
- The native backend takes in the graph's account of each cycle without
  building anything per node. The profiler sends one event per graph cycle,
  hundreds a second at a short quantum, and each was put through the general
  decoder, which turned every node in it into a list of boxed fields to read two
  numbers out of: 9400 bytes of garbage per event on a graph of 64 nodes, on the
  heap a sink's process callback shares. A walk aimed at the follower blocks now
  reads the node and its missed count in place, and the count is written into a
  counter found through an index keyed by the primitive id. A map keyed by a
  boxed id was the first attempt and still cost sixteen bytes per node per
  cycle on JDK 22, which boxes every id past 127 for each lookup. A test holds
  the whole path, the walk and the write, under a byte per node.
- The D-Bus loop waits on the bus rather than on a clock. It used to block in
  `dbus_connection_read_write` for a fixed 100 ms, and nothing queued from Java
  could cut that short, so a published signal waited up to one interval before
  it left: measured at 54 ms on average and up to 99. A read of three other
  players took 956 ms, one interval per round trip. The loop now waits on the
  connection's descriptor beside an eventfd of its own that a queued message
  writes to, and the same measurements are 1.0 ms for a signal and 13 to 20 ms
  for the three players. Idle wakeups fall from ten a second to one. Where the
  wait cannot be built, a transport with no descriptor or a libc without
  eventfd, the timed wait stays.
- Kotlin 2.4.21 and slf4j 2.0.20, which `libsound-audio`, `libsound-session`
  and `libsound-dbus` expose as an `api` dependency.

### Fixed
- **The Windows mixer let go of a disconnected session from inside the audio
  service's own callback.** `OnSessionDisconnected` unregistered the session's
  notification and released the session there, on the service's thread, which
  the documentation for `IAudioSessionEvents` names as two things a client must
  never do in a callback. Both now happen on the mixer's own event thread, ahead
  of the `Gone` event, the way everything else the callbacks trigger already
  did.
- `bufferNanos` took any value, and each backend made its own sense of one
  outside a sensible range. A zero or a negative came out as one frame on the
  libpulse and JavaSound paths, as a ring of 4096 frames on the native one and
  as a full device slice on CoreAudio, so one config asked four backends for
  four different buffers. A large enough number overflowed the byte count of
  the native ring and failed the open outright.

  Every backend now takes the same rule from `BufferLimits`. A depth below
  1 ms is raised to it and one above 2 s is lowered to it, and zero or less is
  treated as no depth at all, so the backend does what it does when nothing is
  given: the latency profile on libpulse and PipeWire, the backend's own
  default on the others. The number is corrected rather than refused, because throwing
  where a published config used to answer would break a caller for a value the
  server would have adjusted anyway. The correction is logged as a warning, once
  for each number, so a player that opens a sink per track does not repeat it.
  `bufferNanos` itself still reads back what was written.
- **Recording one application on pipewire-pulse refused a stream that had only
  just appeared.** pipewire-pulse lists a playback stream as soon as its node is
  on the graph, and the session manager links it to a sink a moment later. In
  between, the stream reports no sink, and `createSource` with that id in
  `captureStream` threw as though the stream were not there. An id taken from
  `VolumeMixer.streams()` and used straight away landed in that gap often
  enough to fail a CI run. The Pulse backend now waits up to two seconds for
  such a stream to reach a sink, polling outside the lock other round trips
  take, and refuses it after that. A stream the server does not have is still
  refused at once.
- **A `PullPump` whose thread was interrupted could not be started again.** The
  idle sleep and the blocking write both raise on an interrupt and nothing
  caught it, so the thread ended while `isEnded` still answered false, and the
  next `start` called `Thread.start` on a thread that had already run, which
  throws. A write that failed for any other reason left the pump in the same
  state. The loop now leaves cleanly on an interrupt, with the flag restored,
  and any exit that is not a close ends the pump and records its cause in
  `failure`. `start` refuses an ended pump as it always said it would. The
  thread is started once in the pump's life, so no exit can reach a second
  `Thread.start`.

  The interrupt is checked on every period as well as wherever a wait notices
  it, because libpulse parks a write in native code that no interrupt reaches,
  and a pump feeding that backend would otherwise go on playing through it.

  A pump whose source reported end of stream lets its thread go. It used to
  keep polling for a `start` it was going to refuse until somebody closed it.
- `AudioSource.framePosition` meant two things on the two Linux capture paths.
  The libpulse source answered from the server's clock, which counts audio a
  slow reader lost like any other. The native PipeWire source counted only the
  frames its ring had room for, so its timeline got shorter by every overrun:
  measured after a two second stall, it reported 4096 frames against 99328
  dropped. A recorder laying that audio beside video put everything after the
  gap early by the length of it.

  The contract now says which one is meant. The position is the device's clock
  and counts what an overrun dropped, so `framePosition() - overrunFrames()` is
  what reached the stream, and the contract suite asserts that the position is
  never less than what was read plus what was dropped. The native source and
  `FakeAudioSource` count that way now. The JavaSound fallback sees neither its
  losses nor their length, which keeps the relation true and is written down as
  one more thing the fallback cannot tell. A source of a consumer's own that runs
  against `AudioSourceContract` from the test fixtures is held to it as well.
- **One MPRIS player that did not answer froze the reader for everyone.** The
  bus connection made each round trip with `send_with_reply_and_block` on its
  only thread, so a player that took a request and never replied held the whole
  connection for the five second timeout. No signal from any other player was
  read in that time, and every `players()` and `control()` a consumer made
  queued behind it. The reader also read each newly appeared player on the
  thread that delivers events, so the same player held every other player's
  events there as well.

  The connection now sends a call and goes back to the bus. Each reply is
  matched to the round trip waiting for it by its reply serial as the loop pops
  it, and the loop keeps each call's deadline itself. A peer that never answers
  costs the one caller that asked it. A refusal still reaches the caller in the
  peer's own words, and a call that runs out fails with the same `NoReply` name
  libdbus gives one.

  A player that has just appeared is read on a thread of its own. Changes it
  sends while that read is out are kept and laid over the answer in order,
  where they used to wait behind the read in the event queue.
- **A reply to a libpulse request that had timed out answered the next one.**
  A wait that gives up cancels nothing, and the server's reply then arrives
  while another request is waiting. The mixer guarded one walk against this and
  left five other places open, and the backend guarded none: a device list read
  as complete with half of it missing, a meter that did not open, a setter
  reporting the previous call's success, or a capture opening another stream's
  monitor. Every round trip on both now carries a generation, and a callback
  ignores a reply that is not the current one's.
- One stream event the libpulse mixer could not read dropped every event after
  it in the same batch, a `Gone` among them, so a subscriber could keep a dead
  row. Each event is now read on its own.
- The Windows mixer checked whether it was closed, and emptied the values it
  owed back, outside the lock its setters hold. A slider moved while it closed
  could record the value it was replacing as the original, and leave another
  application's volume changed for good. Both now happen under the lock, and a
  setter that cannot read the value it replaces refuses the write rather than
  make one nothing could put back.
- State written on one thread and read on the writing one was not published.
  A volume set through JavaSound, a limiter's release and a biquad's
  coefficients and history could simply never arrive. Those fields are
  published now. And in both processing decorators a flush that landed while a buffer was being processed was written over
  when that buffer ended: the limiter's reduction and the filter's memory of
  the old position carried into the new one, which is the one thing a flush is
  for. A flush is now a request the next buffer takes up. `LimiterSink.reduction`
  is published once a buffer rather than once a frame.

## [0.2.0] - 2026-09-15

### Fixed
- **A stream pointer was read outside the lock that destroys it**, on both Linux
  backends. Every reader took the field, checked it against null and only then
  took the lock: a teardown running in that window freed the stream, and the
  call that followed read freed memory inside the sound library, or wrote to it
  through the volume control. The scenario is the one the sink contract
  prescribes rather than a contrived one, since a clock reads the playhead from
  a thread that is not the writer while a watchdog may close the sink. The read,
  the check and the call now sit inside one locked block, and teardown claims
  the pointer inside the same one.
- **The same read outside the lock, in the places that pass missed.** The
  libpulse capture stream took the field before taking the lock in seven of its
  methods, and the native capture stream published its pointer after the lock
  had been given up rather than inside it. The second is the shape the playback
  side already carries a comment about: a close arriving in that gap finds
  nothing to disconnect, frees the arena holding the upcall stubs, and leaves a
  connected stream calling through them on the next graph cycle.
- Taking the libpulse mainloop lock after the context had begun tearing down
  was a jump into freed memory rather than a call that fails, and a caller that
  passed a backend's or a mixer's closed check a moment earlier did exactly
  that. The lock is refused once the teardown has begun, which narrows the
  window the way the native loop already does and turns the rest into something
  a caller can catch.
- An `open` that failed on the libpulse backend left the previous format
  standing while `isOpen` answered false, so a consumer walking a ladder of
  encodings read back the shape of the track before.
- Opening a WASAPI sink leaked an `IMMDevice` and an `IAudioClient` on every
  failure, and failing is the ordinary case rather than the rare one: the
  contract suite opens every encoding in turn and the audio engine will not take
  a 64-bit float. Opening the backend leaked its device enumerator the same way.
- A level meter that connected its stream and then could not attach its read
  callback answered null and walked away from the stream, leaving a recording of
  another application's audio that nobody reads and nothing tears down.
- `VolumeMixer.combineSinks` on the libpulse mixer refused the devices it was
  handed. The name and the targets both travel inside a flat module argument and
  both were held to one rule, and that rule carries a length ceiling meant for a
  name this library invents. A sink the server named is routinely longer, so
  combining two ordinary cards answered null.
- The libpulse mixer kept a row for every stream the machine had ever played
  while nothing was subscribed to it. The subscription callback gave up at the
  subscriber check, and the bookkeeping that forgets a stream sat inside the
  dispatch that check skipped.
- `AudioSink.underrunCount` on CoreAudio counted the renders between `open` and
  the first write, which is the defect the native backend's entry below
  describes and the same burst at every open and every track change.
- The macOS session left its command handlers on `MPRemoteCommandCenter` and
  then released the arena they point into. That centre is a process-wide
  singleton which outlives a session, so what it held after a close was a block
  whose invoke pointer named freed memory, and the next media key press would
  have jumped into it. The handlers are taken off first now, through a
  `respondsToSelector` guard so that a command centre which does not recognise
  the call keeps them rather than aborting the process.
- A backend that had been closed still added the channel it was asked for to a
  list the teardown had already walked, in the two backends that checked their
  own flag before adding. The check and the add are two steps, and a close
  running between them left a live stream with nothing left to close it.
- A D-Bus message queued as the connection closed stayed in a queue nobody
  polls. For a send that is a message libdbus never gets back, and for a round
  trip it is also the caller waiting out its whole timeout for an answer no
  thread is going to produce.
- A readiness wait with no bound. `open` on the native backend waited on a
  condition nothing was obliged to signal, so a graph that stopped changing the
  stream's state hung the caller for good and the timeout the code documented
  was unreachable. It is bounded now, and a timeout throws rather than returning
  as though the stream had started.
- An `open` that failed left the sink open, with `isOpen` true and a format that
  had not opened. A consumer walking down a ladder of encodings then wrote into
  a ring nothing would drain.
- `AudioSink.latencyNanos` on the native backend added three quantities as
  though they shared a unit. Only one of the three is counted in the graph's
  rate. The other two are in the stream's own, and a third part of the path was
  not counted at all. A stream at 48 kHz on a graph at 44.1 was exactly the case
  it got wrong.
- `SinkConfig.realtime` was ignored by the native backend. Harmless while that
  backend had to be asked for by name, and a silent loss once it became the
  default: a caller whose lowest latency profile worked before got an ordinary
  thread and no line saying why.
- A capture period longer than the internal scratch was dropped without being
  counted, which is the one thing `AudioSource` says must never happen. The same
  callback also took the graph's chunk offset and length without holding them to
  the mapping, where the playback half already did.
- `AudioSink.underrunCount` counted the gap between `open` and the first write.
  Opening starts the device, so every period before a consumer began feeding
  came up short, and the number a consumer watches to decide whether it asked
  for too little buffer reported a burst at every open and every track change.
- Devices whose `media.class` the graph qualifies were dropped from both lists.
  A loopback microphone is `Audio/Source/Virtual` and a device that plays and
  records at once is `Audio/Duplex`, and neither matched the bare names.
- `AudioSink.accepts` answered true above the channel count the graph can carry,
  where the contract says a false answer is exactly an open that would throw.
- The WASAPI sink claimed a 64-bit float and the audio engine refuses one, flag
  to convert included, because the mix format is a 32-bit float. The same rule
  broken on the other platform, and the contract suite is what caught both.
- The native PipeWire backend answered with a backend on a machine that had
  libpipewire installed and no graph running. Loading the library and starting a
  thread loop reaches no server, so nothing before the first sink touched a
  socket and there was no connection to fail. Harmless while that backend was
  reachable only by name, and not harmless as a rung in the chain, because by
  then the selection has committed and the rung below is gone.
- **Anything past stereo was played with its channels in the wrong places on
  Linux.** A `pa_sample_spec` carries a channel count and no positions, and the
  sink connected its stream with a null channel map, so the server applied its
  own default. That default is not a reordering of what a decoder sends: six
  channels resolve to front-left, front-left-of-center, front-center,
  front-right, front-right-of-center, rear-center, with no low frequency channel
  in it at all. A 5.1 stream handed over in FFmpeg's order played its right
  channel out of a front-left-of-center speaker and its low frequency channel
  out of the front right at full level. Wrong from three channels upward, and
  reported by nothing. The map now travels with the format, and what the server
  received is asserted through `pactl` rather than through this library's own
  binding.
- `VolumeMixer.restoreAll` puts back the card profile and the device port. Both
  are set through public methods, both outlive the process, and neither was
  recorded, while the mixer's documentation said every change was. They are also
  the two a user cannot undo from a volume slider: a card carries a profile
  because somebody chose it, often for a reason that is not visible from the
  outside, and a process that replaces one and exits has taken a decision away
  without leaving anything on screen that connects the two.
- `VolumeMixer.createVirtualSink` honours the channel count or refuses it. It
  clamped into a table of two, so a caller asking for a six-channel bus was
  handed a stereo one, with a successful return and a device id, and found out
  by hearing four of its channels vanish.
- `AudioSink.latencyNanos` means the same thing everywhere. Three backends of
  four reported what the client had queued while the contract specified the whole
  path, each with a comment explaining why the contract was wrong. WASAPI now
  asks `GetStreamLatency`, which had been bound and never called, and
  `Capability.TOTAL_LATENCY` says which kind of number a backend gives, so the
  two that cannot report the device's share say so instead of redefining it.

### Added
- **A native PipeWire backend**, reaching the graph with no compatibility layer
  in front of it. A stream in each direction, passing both contract suites
  against a live graph, and it takes what the layer cannot carry: all five
  encodings including the 64-bit float `pa_sample_format_t` has no name for, and
  every one of the forty channel layouts FFmpeg names, four of which the
  libpulse backend refuses. It lists devices and follows them changing, through
  a registry connection of its own, and sets the stream's own volume as a
  control on its node.

  It reports the same capabilities as the libpulse backend on the same graph,
  with one exception. Which device is default comes from the metadata object the
  session manager writes it into, bound and listened to rather than guessed at.
  A device's own volume and mute come from a parameter of its node, subscribed
  rather than polled, so a slider somebody else moved arrives as an event, and
  both scales agree with the libpulse side without conversion. One application's
  output can be recorded, aimed by the same id `VolumeMixer` hands out, and an
  id naming nothing on the graph is refused rather than left to connect to
  whatever was going anyway, which for a capture would be a microphone.

  The exception is the sample cache, which is a PulseAudio protocol feature with
  nothing behind it in the graph, and this backend says so rather than
  pretending otherwise.

  **It is what `AudioBackends.open` returns on Linux now**, with libpulse below
  it and JavaSound below that. The rung below stays supported for the two
  machines that need it: one running real PulseAudio, where the native path has
  no graph to reach, and one running PipeWire without `pipewire-pulse`, which
  would otherwise fall all the way to JavaSound.

  `-Dlibsound.backend=` still pins either, and a name that matches nothing fails
  rather than quietly selecting something else, because a run that asked for one
  backend and measured another says nothing about either.
- **A mixer read off the graph**, for the machine that had none. `VolumeMixers.open`
  answered with a libpulse mixer on every Linux machine, which is nothing at all
  on one running PipeWire without `pipewire-pulse`, and that is one of the two
  machines the libpulse backend stays for. It is also where a capability stopped
  being honest, since the native backend reads each device's volume and the
  capability covering that says the volume can be read and set.

  It covers what the graph owns: every stream in both directions with its
  volume, mute and device, moving one, each device's own volume and mute,
  choosing the default, devices that do not exist in hardware, a level meter,
  and stream events worked out from the one coarse signal the graph gives.
  Cards, profiles and ports are absent and said to be absent. Combining several
  devices into one is there as well, which is not a factory object on the graph
  but a module loaded into this process's own context, so the device belongs to
  this connection the way the others do.

  Moving a stream is claimed only where the object it is written into is bound,
  because a graph running without a session manager has nothing that would act
  on it, and a device menu is a control not worth drawing where it cannot work.

  Every setter waits for the graph to answer rather than for the request to go
  out, which is what the interface asks for and what lets a slider spring back
  when the stream it was dragging closed. A volume is written one entry per
  channel off the count the node's own channel map reports, and a device created
  with a channel count is refused rather than handed back narrower.

  A device it creates belongs to its connection rather than to the server, which
  is a different lifetime from the module the libpulse mixer loads and the one
  this call's own obligation wants: a virtual sink left behind is a device
  somebody finds in their settings and cannot account for.
- The native PipeWire sink counts both kinds of gap. It counted cycles where the
  graph asked for audio and the ring had less, which is the one a process
  callback can see, and missed the one a short latency profile actually
  produces: a cycle this node did not answer at all, which increments nothing
  because nothing ran. Measured at a 2.67 ms quantum with a thread allocating
  hard beside the stream, the graph recorded 112 missed cycles in twenty seconds
  while the number a consumer is told to watch stayed at zero.

  The graph keeps that count and publishes it through the profiler object, which
  is where `pw-top` reads its error column, so the registry binds it and the sink
  adds this node's share. Two things had to be found out rather than read: a
  global need not carry a property dict and this one carries none, which the
  registry was dropping before it looked at the type, and a profile event is a
  struct of objects rather than one object, which a reader expecting the second
  found nothing in and said nothing about. The event's shape is asserted against
  bytes the library's own builder emits. The dictless global is not, because a
  builder has no way to produce one: what covers it is a live graph, where the
  profiler is exactly such a global and the suite requires it to be found.

  Binding an extension interface also needs that extension's protocol marshaller,
  which ships inside its module rather than in `protocol-native`, so the module
  is loaded into this process's own context the way `pw-top` loads it. A graph
  whose daemon does not publish a profiler contributes nothing here and the count
  stays what it was.
- `AudioSink.writableFrames`, which is how many whole frames the device will take
  without the write parking. The blocking write is the pacing a decode loop
  wants and the wrong shape for a consumer that already has a loop: a thread
  parked in a write is a thread not decoding the next frame and not answering a
  seek, and until now there was no other way in. Every backend could already
  answer, through the ring's free space, `pa_stream_writable_size`,
  `IAudioClient::GetCurrentPadding` and `SourceDataLine.available`, and the
  contract simply did not ask. `write` is unchanged: it still takes everything
  or throws, and this is the question to ask before calling it. A decorator
  reports its own room on top of the device's and never less than the device
  will take, which is the latency rule seen from the other end.
- `VolumeMixers.open` takes an optional set of capabilities the caller needs, the
  same way the backend selection does. The native mixer's capabilities are a
  subset of the libpulse one's, short by cards, profiles and ports, so the
  widest goes first here, which is the opposite order from the backends: there
  the native rung offered something the rung below did not, and going direct
  cost nothing, where going direct here would take a consumer's card panel away
  on every machine that has the shim installed. Naming a capability therefore
  cannot move the choice on such a machine. What it does is refuse on the
  machine that has no shim, where a panel whose whole feature is a card's
  profile is told null instead of opening a mixer whose card list is empty.
- `AudioBackends.open` takes an optional set of capabilities the caller needs
  and answers with the first backend that offers them. The two Linux rungs
  differ by one, the sample cache, and promoting the native one without this
  would have taken a working feature away from anyone using it. The same
  question `capabilities` already answered, asked one step earlier, and for the
  consumer that cannot adapt rather than the one that can. Naming something no
  backend on the machine has answers null, because handing back one that was
  already told it would not do is worse than saying so.
- A connection to the graph knows what is on it before it returns. Enumeration
  there is an event stream rather than a call, so nothing returning meant the
  list was complete, and what stood in for that was a fixed wait. A wait long
  enough for a quiet machine is a coin toss on a loaded one, and losing it means
  an empty device list from a backend that says it can enumerate. It now waits
  on a sync, which the graph answers only after everything it had already
  queued.
- `PcmRingBuffer.readFully`, the blocking read the capture direction needs. The
  rule the class was written around turned out not to be about reading or
  writing: it is about which side the device is on, and the side the consumer is
  on can wait and must. Playback had the blocking write and capture had nothing.
- `AudioSink.accepts` and `AudioSink.acceptedEncodings`, with the mirror on
  `AudioSource`. Backends accept different sets and there was no way to find out
  which but to call `open` and catch. `accepts` is true exactly when `open`
  would not throw for want of the shape, and the contract suites assert the pair
  against every encoding on every backend.
- `Capability.CHANNEL_PLACEMENT`, which says whether a sink tells the device
  what each channel is or only how many there are. Present on the libpulse,
  WASAPI and PipeWire backends.
- `Capability.TOTAL_LATENCY`, which says whether `latencyNanos` covers the
  device's own path or only what this client has queued.

### Changed
- `AudioBackend.createSink` throws `AudioException` once the backend has been
  closed, on every backend. Three of the five used to hand a sink back instead,
  two of them onto a connection that had already been torn down, and a fourth
  refused with an `IllegalStateException` that a consumer catching what the
  contract promises would not have caught. A consumer that never uses a backend
  past its own `close` sees no difference.
- The JavaSound fallback takes `U8` and `S32LE` as well as `S16LE`. It always
  could: the accepted set is now read out of the JVM through
  `AudioSystem.isLineSupported`, on the same walk the open makes, rather than
  declared here.
- The WASAPI sink writes a `WAVEFORMATEXTENSIBLE` rather than a plain
  `WAVEFORMATEX`, so all five encodings go across, along with how many of a
  sample's bits carry signal and what each channel is. The plain form can say
  none of the three.
- A layout naming a channel position the platform cannot express is refused at
  `open` rather than carried with that channel missing from the map. Eighteen of
  the thirty-six positions FFmpeg names have an equivalent on both libpulse and
  Windows. The rest are the wide pair, the downmix and binaural pairs, a second
  low frequency channel and the bottom row. `ChannelLayout.unspecified` is the
  documented way to send the same audio and take the platform's own ordering.
- A crash log committed into `libsound-session` is removed from the tree. It
  carried the machine that produced it: the command line, the environment, every
  loaded library and the memory map.

## [0.1.0] - 2026-09-09

### Changed
- The default buffer is 40 ms rather than 200. The old number was measured for
  the JavaSound fallback, where it is the right answer, and then applied to
  three backends that can do far better. A library whose first purpose is
  latency cannot keep it as the default. A consumer that wants the old
  behaviour asks for `LatencyProfile.RELAXED` and gets exactly 200 ms.
- `VolumeMixer.streams()` returns capture streams alongside playback ones,
  because a person looking at their machine sees one picture of it. A panel
  that draws half of that filters on `AudioStream.direction`, and
  `Capability.CAPTURE_ENUMERATION` says whether the capture half can appear at
  all.
- A stream id names the facility it came from. A sink input and a source output
  can carry the same index at the same time, so an index alone would have a
  volume set on one landing on the other.
- `AudioSink.latencyNanos` is specified as the whole path: what is queued here,
  plus the server's share, plus the device's. A consumer estimating the middle
  term would get it wrong differently on every machine.
- A property set on a session nobody is listening to is refused rather than
  answered empty. `CanControl` already said false there, and the specification
  says a set made then has no effect and raises an error, but `Volume` was
  accepted and delivered to no handler. A widget then draws the value it asked
  for over a player that never heard the request, which is the same argument
  this library already makes for refusing `OpenUri` instead of answering it
  politely.

- Commands reach a consumer on a thread of the session's own rather than on the
  one that talks to the bus, which is what both other backends already did and
  said so in the same words. `Quit` is what made it urgent: its natural handler
  closes the session, closing joins the bus thread, and a handler running on
  that thread was a thread waiting for itself, followed by the connection being
  leaked on purpose rather than freed under a caller still inside it.
- Every `Can` property answers false where nothing is listening. The
  specification is explicit that a client meeting `CanControl` false must assume
  no method is implemented and every other `Can` property is false, so
  advertising `CanPlay` true beside it described an object that does not exist.
- `DesktopEntry` is absent rather than blank where a consumer named none. It is
  the fifth property the specification marks optional, and the one a desktop
  appends `.desktop` to when it looks for an icon, so an empty string sent GNOME
  and KDE looking for a file called `.desktop`.
- Two source-incompatible changes, both safe today because nothing is published
  and neither is silent: `SessionCommand` is sealed and gained five members, so
  an exhaustive `when` over it without an `else` stops compiling, and
  `SessionConfig` gained `canSetFullscreen` between `canRaise` and
  `windowHandle`, so a positional construction that reached the window handle
  now fails on the type.

- `Capability.SESSION_LOOP_SHUFFLE`, `SESSION_FULLSCREEN` and
  `SESSION_RAISE_QUIT`, so the three new session surfaces are queried rather
  than discovered by failing, like everything else here. `SessionState` is
  shared by three platforms and only MPRIS carries any of them: a consumer that
  published a repeat mode on Windows was publishing into nothing, and the guide
  told it to ask a capability that did not exist.

- `tools/wasapi-capture-probe.c`, which asks the one question the Windows half
  of capture waits on: whether a session manager activated on a capture endpoint
  enumerates anything. It prints the render endpoint beside it as a control,
  because a machine with nothing recording and an endpoint that cannot be
  enumerated look identical in a single run.
- `:libsound-session:sessionSmoke`, the session's own hand check. A suite can
  prove a message is well formed and cannot prove a desktop drew it, that the
  artwork arrived, or that a key on a keyboard reached the process, which is
  what the SMTC row has been waiting on.
- The vtable slots of `IAudioCaptureClient` and its interface identifier, in
  `tools/wasapi-oracle.c`. Half of an open question in section 6.2 of the plan,
  and the half that never needed a Windows machine.

- `libsound-dsp`, the processing module the decorator rules were written for.
  A gain, a biquad with the usual designers, a limiter and a tap, each a sink
  that wraps a sink, each passing the decorator fixture, and a stack of them
  passing it too. It depends on `libsound-core` alone and carries core's Java
  floor rather than the backends', because it is arithmetic over a buffer and
  needs neither Panama nor a platform library. Nothing that only plays audio
  carries any of it.
- `TapSink`, which is not a filter and is the one most consumers want first. A
  level meter, a spectrum or a waveform needs the samples, and a consumer that
  plays audio already has them: the tap is how they are seen without a second
  copy of the pipeline. It changes nothing, holds nothing, and adds no latency.

- Documentation on every public symbol of every published module, and a build
  that fails without it. Dokka reports what is undocumented and its warnings
  are errors, for the same reason the Kotlin ones are: a warning that does not
  fail piles up unseen behind the build cache. It caught a broken cross
  reference on its first run, which would have rendered as a dead link in the
  javadoc jar. `libsound-dbus` opts out and says why: nothing there is offered
  to anybody, and a reader who reached those types needs the module's own
  documentation rather than a line on each of seventy handles wrapping a
  libdbus call of the same name.

### Fixed
- A seek sent by a desktop is accepted rather than dropped as stale.
  `mpris:trackid` went out escaped into an object path and came back raw, and
  `SetPosition` carries the track the sender believed was playing so a consumer
  can reject a stale one: an escaped path never equals the id it was made from,
  so every scrubber in every media widget moved and nothing happened. The
  escaping is reversed on the way in now, and a track id read off somebody
  else's player goes back to them untouched, because the path they published is
  the one they compare against.
- `players()` no longer undoes what a signal did while it was reading. The
  round trips happen off the lock and the answers were written back under it
  without checking whether anything had arrived in between, so a row could go
  back to before a change a subscriber had already been told about, and the
  next unrelated signal then reported the change undone.
- Signals are resolved and merged off the bus thread. Turning a sender into the
  name it is known by can cost a round trip per player already listed, and the
  connection's own documentation says a handler must not block, because the
  thread it would block is the one the answer has to arrive on. Enumeration
  records each owner as it goes, so the common case is a map lookup.
- A `Properties.Set` carrying fewer arguments than its signature took the
  process down. `dbus_message_iter_init` proves there is a first argument and
  nothing more, and `dbus_message_iter_recurse` on an iterator that has run out
  asserts inside libdbus, which answers a failed assertion with `_dbus_abort`.
  Measured as a SIGABRT that killed the test JVM, reachable by any process on
  the session bus, and present since the session was written. The shape is
  checked before it is read now, here and on the reading side, where an `as`
  arriving where an `a{sv}` was expected reached the same abort through the
  metadata walk. A `Set` whose value is a container that is not a variant is
  refused for the same reason rather than read through: `ssad` used to have its
  first array element taken as the value and acted on.
- A method call this object cannot route is answered rather than dropped.
  Messages are pulled off the connection by hand, so libdbus never runs the
  dispatch that would reply for us, and a call on another object path or an
  interface we do not carry left the caller waiting out its own timeout.
  Walking the object tree from the root is what `busctl` and `gdbus` do, and it
  sat for twenty-five seconds.
- `xesam:trackNumber` goes out as `i`, which is what the metadata specification
  says. As an int64 the key was on the wire and invisible to every reader that
  follows the specification, this library's own included.
- `MinimumRate` and `MaximumRate` describe the rate actually being reported. A
  player publishing 1.5 declared a range of 1.0 to 1.0 around it, which the
  specification forbids and a speed control cannot draw.
- `org.freedesktop.DBus.Peer.GetMachineId` is no longer advertised, because
  nothing answers it. The introspection document says what this object does.
- Setting a property that exists and is read-only answers `PropertyReadOnly`
  rather than `UnknownProperty`, which told a client the property was not there
  at all.
- A dictionary entry whose value the writer declined is given up rather than
  closed. Closed, it left a key with no value, and libdbus answers that with an
  assertion and a core dump rather than with a rejected message.
- A round trip that outlives the caller's patience releases the reply the bus
  thread collects for it afterwards. A peer that has wedged leaked one message
  per call for as long as it stayed wedged.
- The reader waits for its dispatch thread before it frees the bus, which is
  what both other backends already did. The thread reads a player it has just
  seen appear, through handles bound to the arena being freed.

### Added
- Repeat, shuffle and fullscreen over MPRIS, in both directions. `LoopStatus`
  and `Shuffle` are the two properties standing between this player and every
  desktop widget that draws more than transport buttons, and `Fullscreen` is
  the root property a video player is expected to carry. All three are optional
  in the specification and optional here: `SessionState` holds them as null
  until a consumer publishes one, and a session that published none leaves them
  out of `GetAll`, answers an unknown property to a `Get`, refuses a `Set` and
  says the same thing in its introspection, which is where a widget decides
  what to draw. Null is not `LoopMode.NONE`: the first means there is no queue
  to repeat, the second means there is one and it is not repeating, and
  publishing NONE for a radio stream would put a button on it that changes
  nothing. A property that goes away afterwards is announced through the
  invalidated array, the only thing the protocol offers for one that is no
  longer there, and the reader follows it.
- `Raise` and `Quit` arrive as commands, gated on the `canRaise` and `canQuit`
  the session configuration advertised. Both were answered and dropped before,
  so a consumer that claimed either had a control the desktop drew and nothing
  acted on. `SessionConfig.canSetFullscreen` is the third of the same kind, and
  the reader reports all three for other players so a widget can ask before it
  draws.
- Latency that means something on Linux. `LatencyProfile` names four targets
  from 200 ms down to 5, `PA_STREAM_ADJUST_LATENCY` makes `tlength` a latency
  the server shortens its own path to meet rather than a buffer size it may
  ignore, and `minreq` goes to a quarter of the target instead of the server
  default, which is the other half of the number. What was granted is logged at
  open and readable at any time, because a profile is a request and the graph's
  quantum is a floor under it. Measured against pipewire-pulse on a 48 kHz
  graph: 200 ms granted 150, 40 granted 30, 10 granted 16.
- A writing thread that wakes on time, through RealtimeKit on the system bus.
  `RLIMIT_RTTIME` is set first, because the daemon refuses a process that has
  not limited how long it may spend at real-time priority, and the priority
  asked for is five, which is what PulseAudio's own daemon uses. Opt-in through
  `SinkConfig.realtime`: the limit is process wide, so it is not something a
  library takes on behalf of a caller that did not ask. A refusal is reported
  once with its reason and `Capability.REALTIME_THREAD` stays absent.
- `AudioSink.underrunCount`, because a latency target nobody can validate is a
  setting rather than a guarantee. The PulseAudio and CoreAudio backends count
  what the device actually did, and the two that cannot say so through
  `Capability.UNDERRUN_COUNT` rather than through a zero.
- Capture. `AudioSource` mirrors `AudioSink` rule for rule, with its own
  contract suite, its own fake, and the same reasons written down: a read
  blocks until the device has produced the frames, a close unblocks one in
  flight, and frames nobody collected are counted rather than lost quietly.
  PulseAudio and JavaSound implement it, the mixer lists what is listening
  beside what is playing, and capture devices are listed with monitors marked
  as monitors, because a monitor is not a microphone and a list that hides it
  cannot record what the speakers are playing.
- Recording one application's output on its own, with no virtual device and no
  routing: a record stream on the sink's monitor, narrowed to one stream by the
  same call the level meter already used. Behind
  `Capability.PER_STREAM_CAPTURE`, and documented for what it is, which is
  reading another application's audio without telling it.
- The device half of a mixer. Devices carry their own volume, mute, suspended
  state and ports. The mixer sets volume and mute on either direction, moves
  the default, switches ports, and lists and switches card profiles, which is
  the bluetooth headset that sounds good or has a working microphone.
- Virtual and combined sinks, with the obligation that comes with them: what
  this process created it removes, and `restoreAll` unloads modules before it
  restores volumes, because a stream restored onto a device that is about to
  vanish ends up somewhere nobody chose.
- A sample cache: a short sound uploaded once and triggered by name, which is
  the shortest path there is to a click that lands when it is clicked. Whether
  a server keeps one is probed at connect with a silent frame that is uploaded,
  looked up and removed, because it is a fact about the server rather than
  about this library.
- The four rules a decorator owes, in `AudioSink`'s documentation and in a
  fixture any decorator can extend. Processing hangs off that seam and the
  contract said nothing about it before.
- `libsound-dbus`, the bus plumbing both the session and audio modules need.
  Published because a consumer's classpath has to hold it, and fenced behind an
  opt-in marker because it is not an API.
- `tools/rt-oracle.c`, which prints `RLIMIT_RTTIME` and the layout of `struct
  rlimit`, and additions to `tools/pa-oracle.c` for sources, source outputs,
  cards, profiles, ports and the device state.
- `libsound-audio`: the Linux output channel. A PulseAudio backend over
  `pa_threaded_mainloop` -- which is also the PipeWire backend, since
  `pipewire-pulse` speaks the same protocol -- carrying an application name, an
  icon and a media role, so the stream is addressable by an EasyEffects rule
  instead of appearing as an anonymous client. Per-stream volume the desktop's
  mixer shows and follows, device enumeration and selection, and events when the
  default moves.
- `libsound-audio`: the mixer -- every playback stream on the machine, its
  volume, mute and device, with events and a per-stream level meter.
  `VolumeMixer` rather than `AudioMixer`, because everywhere else in audio a
  mixer sums streams into one and this one never touches a sample. It is the
  single surface here that writes state outliving the process, so every change
  is recorded against what it replaced and `close` puts back whatever was not
  put back already.
- `libsound-audio`: the Windows output channel and mixer over WASAPI, and the
  macOS one over CoreAudio. The Windows ABI executes on every push against a
  Windows JVM under wine, which checks the vtable slots and the interface
  identifiers rather than the hardware. The CoreAudio contract suite runs
  against a real output unit on a macOS runner.
- `libsound-session`: the media session, both directions. MPRIS publishes a
  player the desktop drives and reads everyone else's; SMTC and
  MPNowPlayingInfoCenter publish on Windows and macOS. The assertions are made
  through `gdbus` and `playerctl` rather than through our own marshalling,
  which would pass on a message no reader could parse.
- `docs/GUIDE.md`, with every example compiled: the samples live in the test
  sources and the build fails when the page and the code drift apart.
- `flake.nix`, a development shell carrying the JDK, a sound server, a session
  bus and the library search path a store-only filesystem needs. CI enters it
  on every push rather than trusting it.
- `libsound-audio`: the JavaSound fallback, behind the same contract and
  reporting through its capability set exactly what it loses -- no stream
  identity, no system volume, no device selection. Its `flush` credits every
  discarded frame as played, so the sink measures that jump and subtracts it;
  without the compensation a seek would anchor a clock a whole buffer ahead of
  the sound.
- Backend selection: try the sound server, fall back, log which one won once.
  Which backend is running decides what a settings screen may offer, so that one
  line is the answer to most reports of a missing control.
- `AudioTestGate` and `LIBSOUND_REQUIRE`: a named backend that turns out to be
  unavailable fails the build rather than skipping. A skipped hardware suite and
  a passing one look identical in CI otherwise.
- The contract suite carries a class-level timeout. A backend that parks forever
  now fails rather than hanging the build -- found by hanging the build.
- `libsound-core`: the contracts and the types every backend and consumer share.
  `AudioSink` and `AudioBackend` for output, `MediaSession` and `SessionReader`
  for the session, `Capability` / `Capabilities` for what a backend can actually
  do, and `AudioFormat` with the frame arithmetic. No dependencies at all, not
  even a logging facade -- a consumer compiles against the contract without
  pulling a backend, libpulse or D-Bus.
- `AudioSink`'s contract is written down rather than implied. The eight
  behaviours a clock depends on -- open starts the device, open resets the
  position, the write blocks until the device takes the bytes, stop freezes the
  position, flush is valid while stopped, the position need not be monotonic
  across a flush, close unblocks a write in flight, volume is best-effort --
  each carry the reason they exist, and each is asserted by a contract suite
  that every backend has to pass.
- `PcmRingBuffer`, the push/pull bridge, with the two failure directions kept
  separate: a device callback cannot wait, so a read fills the shortfall with
  silence and counts an underrun. A producer can wait and must, so the blocking
  write parks and only the non-blocking one reports a partial accept.
- `PullPump`, driving a `PcmSource` into a sink for consumers that are shaped
  around a callback rather than a push loop.
- Test fixtures: `FakeAudioSink`, a bounded device whose playhead the test
  drives, and `AudioSinkContract`, the executable form of the contract. Shipped
  as fixtures rather than test sources so backend modules and downstream
  adapters run the same assertions.
- `tools/pa-oracle.c`: prints `offsetof` and `sizeof` for the libpulse structs
  the backend will read, so the ABI table is transcribed rather than guessed.
- Java 17 floor for `libsound-core` against 22 for the backends. Panama lives
  only in the backends, and a lower floor for the contract keeps it reusable on
  a runtime that has no `java.lang.foreign`.
