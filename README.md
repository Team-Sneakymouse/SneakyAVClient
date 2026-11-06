# SneakySoundClient

Optional Fabric client mod (Minecraft 26.2) for the SneakySendSound server plugin. Protocol:
[`SneakySendSound/docs/companion-protocol.md`](https://github.com/Team-Sneakymouse/SneakySendSound/blob/main/docs/companion-protocol.md) (channel
`sneakysendsound:v1`, version 1).

What it does:

- Says `HELLO` on join and keeps a server clock offset (PING every 2 s, 5 quick ones after `WELCOME`, lowest RTT of
  the last 10).
- Caches offered sound files in `<gameDir>/sneakysendsound-cache/<sha256>.<ext>` and only downloads (`WANT`) what it
  doesn't already have.
- On `PLAY`, decodes the file (ogg via JOrbis, bundled; wav via javax.sound), downmixes to 48 kHz mono and plays it

  through a client-local Simple Voice Chat static channel (volume category `sendsound`), frame-locked to the server
  clock. Late starts skip ahead.
- Karaoke: while a karaoke play runs, each mic frame from SVC's `ClientSoundEvent` is Opus-encoded (Concentus, bundled)
  and sent as `VOCAL`, stamped with the track position you were hearing.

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

The jar is `build/libs/sneakysoundclient-<version>.jar`.
