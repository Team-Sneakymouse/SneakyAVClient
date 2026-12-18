# SneakySoundClient

Optional Fabric client mod (Minecraft 26.2, 26.3 and 26.4: one jar) for the SneakySendSound server plugin. Protocol:
[`SneakySendSound/docs/companion-protocol.md`](https://github.com/Team-Sneakymouse/SneakySendSound/blob/main/docs/companion-protocol.md) (channel
`sneakysendsound:v1`, version 1).

What it does:

- Says `HELLO` during configuration (so a current server knows about the mod before the player spawns) and again on
  join until `WELCOME` (for older servers), and keeps a server clock offset (PING every 2 s, 5 quick ones after
  `WELCOME`, lowest RTT of the last 10; PONGs are timed when they arrive on the network thread). If PONGs stop for
  10 s (the server's plugin was reloaded), it says `HELLO` again, at most 30 times.
- Caches offered sound files in `<gameDir>/sneakysendsound-cache/<sha256>.<ext>` and only downloads (`WANT`) what it
  doesn't already have. It takes chunks only for a file it asked for on that connection, up to the size offered (at
  most 256 MiB, 4 downloads at once; one that takes no new chunk for 30 s is dropped, checked every few seconds), writes
  them straight to a new temp file (never through a link) and keeps the cache under 1 GiB, downloads in progress
  included, removing the files used longest ago. If it can't look through the cache folder, it downloads nothing new
  until a look works (it skips the look while it knows it's under the quota by what it stored itself). Partial
  downloads are deleted when the game closes or the connection ends. A download finished after a disconnect isn't kept. Only files it
  made are ever removed, and not ones it just said `HAVE` for or is playing (held from when the play finds the file
  until it ends). Nothing is done in a cache folder that is a link, checked before each operation; that stops
  mistakes and other programs' links, not a local attacker who swaps the folder between check and use (one who can
  already runs as you). A cached file counts only while it's still there at its size. `HAVE`,
  `WANT`, `VOCAL`, `STARTED` and `FAILED` go only to the server that the request or `PLAY` came from.
- On `PLAY`, decodes the file, chosen by its first bytes (`OggS`, or `RIFF`…`WAVE`) and never by its name: Ogg Vorbis
  via JOrbis, as vanilla does; WAV read here, never through Java Sound, and only uncompressed PCM (format 1, or
  EXTENSIBLE with the PCM subformat) at 8, 16 or 24 bits, at most 1024 chunks before the audio, a data length of 0
  or 0xFFFFFFFF meaning to the end of the file; anything else is turned down. At most 10 minutes, 8-192 kHz,
  8 channels; an Ogg whose comment or setup header asks for more than it holds, or for codebooks or residue tables
  over a few tens of MB, is turned down before JOrbis reads it), streaming it through downmix and resampling into 48 kHz mono 16-bit, with 128 MiB for all decoded audio
  together. A file is decoded once however many plays want it at the same time, and a decode nobody waits for any
  more is cancelled. It plays it
  through a client-local Simple Voice Chat static channel (volume category `sendsound`; one fixed channel per
  playback slot, at most 4, reused by every play), timed by this client's own
  monotonic clock: the server clock is read once, to place the start, so later clock changes don't move the track.
  Late starts skip ahead. Plays share 4 threads; one whose file, clock or decoding isn't ready 30 s after the `PLAY`
  arrived gives up, even while it waits for a thread. A `PLAY` with a volume that isn't above 0, a negative start, or
  a start over 30 s after it arrived or more than the longest track ago is turned down.
- Voices (`VOICES`): plays a server's songs and effects from their cached files instead of as voice chat, where and as
  loud as voice chat would: at a point, on an entity (on its loaded position) or flat, with the server's fades, and
  with your voice chat volume for the voice's slider. It opens the sound device voice chat
  plays on, apart from Minecraft's and voice chat's own, while you're on such a server, and follows your choice of
  device within a second. A song's file is decoded a little ahead as it plays, so it takes no more memory than an
  effect. At most 32 at once. While the engine can't play (no voice chat installed, no sound device, an OpenAL without
  what it needs) it tells the server, which goes back to voice chat, and it tries the device again in a while, or at
  once when you choose another. Every 2 s it tells the server which voices it has, so one that got lost on the way
  goes back to voice chat too, and it ends them itself when the game stands still for 4 s.
  Known limits: a sound device that takes the sound and loses it without an error (some virtual ones) isn't noticed, so
  voices are silent there until you choose another; and Simple Voice Chat's own recordings don't have the voices this
  mod plays, as they never reach voice chat.
- Karaoke: says `STARTED` once the track is audible (the server mutes your normal voice then), and `FAILED` with a
  reason at most once: before `STARTED`, or after it if playing stops other than at the track's end (voice chat
  turned off, an error), so the server unmutes. A play that ends before its first frame, or on its own before its
  `STARTED` went out, says `FAILED` too, and so does one while voice chat is turned off or not set up yet (it would
  play nothing). After a `STOP` nothing is said. Nothing queued for a play
  goes once it's stopped. While a frame of the track went out in the last 100 ms, and after the track ends on its own
  for the output latency (`karaoke-latency-ms`) and two frames more (about 200 ms by default; a `STOP`, a disconnect
  or voice chat stopping ends that at once), each mic frame from SVC's `ClientSoundEvent` (SVC fires it only for what it
  sends to the server itself: push-to-talk held or voice activated, not muted or disabled) is Opus-encoded
  (Concentus, bundled) and sent as `VOCAL`, stamped with the track position you were hearing.

Simple Voice Chat is optional: without it the mod still caches files, but playback and karaoke are off.

Config: `config/sneakysoundclient.properties`, `karaoke-latency-ms` (default 160): your audio output latency.

Music folders: `config/sneakysoundclient-music-folders.txt`, one folder per line (created with instructions on first
start). Before downloading a song, the mod looks there (and in subfolders) for a file with exactly the server's bytes:
same size, same SHA-256. A match plays from where it is and is never downloaded or copied. Only files of the offered size
are read, so a big library costs one folder walk, repeated at most once a minute when a song isn't found. The file must be
the identical file the server has (for example, downloaded from the same place); the same song encoded differently won't
match. The folders are never written to.

## Build

Java 25:

```
./gradlew build
```

The jar is `build/libs/sneakysoundclient-<version>.jar`. It is built against 26.2 and runs on 26.2 to 26.4
(`fabric.mod.json`: `>=26.2 <26.5-`). Minecraft 26.x isn't obfuscated, so the same classes work on each; compiling
against a newer version gives byte-identical classes. The mod has no mixins. Check a new version the same way before
widening the range, for example:

```
./gradlew build -Pminecraft_version=26.4 -Pfabric_api_version=0.169.2+26.4
```

Building for 26.4 needs Loom 1.19.7 and Gradle 9.8 (set in `build.gradle` and the wrapper). If a version ever needs
different code, build one jar per version from branches with their own `minecraft_version` and range.
