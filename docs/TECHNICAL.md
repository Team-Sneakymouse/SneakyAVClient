# How SneakyAVClient works

Details for developers. For installing and using the mod, see the [README](../README.md). This is about the audio side;
the video module (26.4 only, not released yet) is in [VIDEO.md](VIDEO.md).

Optional Fabric client mod (Minecraft 26.2, 26.3 and 26.4: one jar) for the SneakySendSound server plugin, with an
in-game audio menu. It replaces SneakyVoiceMixer: remove that mod (Fabric refuses to start with both). It talks to the plugin on the
channel `sneakysendsound:v1`, protocol version 1 (`docs/companion-protocol.md` in the plugin's repository).

It also tells SneakyScreens the player's maximum video quality on `sneakyav:screens`, on join, when the server registers
that channel, and when the player changes it: one version byte (1), then the most picture lines as a big-endian int
(0 = Source, else 1080, 720, 480 or 360). Saved as `max-video-lines` in `config/sneakyavclient.properties`.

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
  with your voice chat volume for the voice's slider and your choice of voice chat's "3D audio type" (Reduced plays a flat
  sound 1.5 to 3 dB louder than Normal, so ignoring it made songs drop as the mod took over). It opens the sound device voice chat
  plays on, apart from Minecraft's and voice chat's own, while you're on such a server, and follows your choice of
  device and audio type within a second. A song's file is decoded a little ahead as it plays, so it takes no more memory than an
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

On a server with SneakyAV's voice chat all of this plays through that instead (`VoiceClient.Output`), with the same volumes:
songs keep Simple Voice Chat's 100 ms of delay, so the karaoke delay you set still fits, and the microphone goes to
karaoke before the noise is taken out, which would take some of the singing with it. There, sounds the server streams come in
the same packets as voices. One is held back for up to half a second until the server said which slider it is on, and it's
played from its entity as you see it, or from the place in the packet while you don't have that entity loaded. They wait for 4
frames before they start, voices for 2.

With neither voice chat the mod still caches files, but playback and karaoke are off.

Config: `config/sneakyavclient.properties`, `karaoke-latency-ms` (default 160): your audio output latency.

Music folders: `config/sneakyavclient-music-folders.txt`, one folder per line (created with instructions on first
start; the Songs tab adds and removes folders at once). Before downloading a song, the mod looks there (and in subfolders) for a file with exactly the server's bytes:
same size, same SHA-256. A match plays from where it is and is never downloaded or copied. Only files of the offered size
are read, so a big library costs one folder walk, repeated at most once a minute when a song isn't found. The file must be
the identical file the server has (for example, downloaded from the same place); the same song encoded differently won't
match. The folders' contents are never written to.

## Hearing from the player's head

Simple Voice Chat listens from the camera, so in third person a sound close to the player could be out of range. This mod
gives it the player's head and where that looks instead (`Ears`, `VoiceChatCameraMixin`), and plays its own voices the
same way: every camera sounds like first person. A spectator hears from whoever they watch. Minecraft's own sounds still
go by the camera. Voice chat versions that keep track of the camera differently (checked with 2.6.28) are left alone.

## Audio menu

Opened by Simple Voice Chat's menu key (**V** unless you changed it); without voice chat it's the same key binding, so a
change carries over. Nothing is rebound: without this mod voice chat behaves as before. Alt+V and Ctrl+Alt+V stay voice
chat's (debug overlay, setup reset), as does V until its first-time setup is done. Its other keys are its own.

It also opens without a server: from the **SneakyAV...** button on Minecraft's Options screen (title screen and pause
menu), and as this mod's settings in Mod Menu, which is optional. Everything that isn't about one server can be set
there, with the microphone test. Players' and sounds' volumes need the server, and so does turning the microphone on:
each server hears a player only after they turned it on there.

- **Settings**: speaker and microphone, microphone and all sound on or off, voice chat's icons showing or hidden (its own
  setting, also on its key), voice chat's settings and menu (groups,
  recording), the game's key binds, the maximum video quality, item textures, and whether creatures are downloaded. With
  SneakyAV's own voice chat, its settings and microphone test instead of voice chat's.
- **Players**: every other player with their head and a volume slider, as "Character name (AccountName)", searchable by
  either. A long name gets most of the row and the account's is cut short; hover over the name to see both in full. Those in voice range (the server's voice distance, or your voice chat group) come first. A talking player's
  name is green.
- **Server sounds**: the volume sliders server plugins registered, plus "Everything else", in groups.
- **Songs**: whether the server has the plugin and what plays its sounds, downloads in progress, deleting saved songs
  (not ones in use, just promised to the server, or inside one of your music folders), the headphone delay, and your
  music folders. Folders are added with the system's folder dialog on 26.2; 26.3 and later have none, so drag a folder
  onto the game window (that works on 26.2 too).

**Character names** come from the server (`NAMES`). Once it has sent one, nothing else is used: someone it gives no
name (no character, `/hidename`, vanished) shows as their account name alone. A server that sends none leaves the tab
list's name, where it differs.

**Meters**: under each slider, what you are hearing from that row now, on a dB scale down to -60: after its volumes,
mute, group and overall volume, fades and distance, so nothing shows for what is muted or out of range. A group's header
adds up its sounds. It reads the signal before the sound device mixes it into its speakers (two speakers each get about
4.5 dB less). **Server sounds** lists only the sounds there has been sound from in the last 5 s with the menu open,
muted ones included, until **All sounds** beside the search box is turned on. **Players** lists everyone, and **Heard
now** there does the same for players. Both start over with the game. While a tab lists only these, the list holds
still while you drag or point at a row's controls, but the names stay current. A tab whose levels this voice chat
version doesn't give lists everything.

What the meters can't know, because voice chat doesn't say:

- "Everything else" has no meter and is listed only with "All sounds" on, so an empty list doesn't mean nothing is playing.
- A server sound still on voice chat that comes from a place shows its full level anywhere in range.
- A whisper fades with distance on the meter as normal speech does.
- Voice chat's last level can be up to 250 ms old, so a short sound's peak stays a little longer.
- Of several voice chat sounds on one slider, the meter shows the latest, not their sum.

Closing a voice chat screen opened from the menu, by its Back button or Escape, comes back to the menu.

On both volume tabs drag a slider to set it (it snaps to 100%, at most 200%; Simple Voice Chat's own screen goes to 400%, and what was set there shows as it is until its slider is moved here), right-click it for 100%; the far left
mutes. **Mute** silences a row and **Unmute** puts its old volume back (at most 200%), also after a restart. Click a header to fold it.
Server sounds lists a slider once this player has heard something on it, and from then on whenever the server has it, so
nothing is given away early and nothing old stays. A group is only there while it has one. Which were heard is in
`config/sneakyavclient-heard-sliders.txt`. Voice chat's own screen lists every slider the server has shown anyone.
A group has a volume on its header, and each slider in it is a share of that: music at 50% with Brickton at 50% plays
Brickton at 25%.

| Group | Sliders whose id is |
|---|---|
| Background music | `music` or `music_...` |
| Vehicles | `vehicle_...` |
| Paladins | `paladin_...` |
| Environment | `env_...`, and `birds` |
| Boom boxes and jukeboxes | `boom_boxes`, `jukeboxes` |
| Other sounds | anything else; no group volume |

The volumes are Simple Voice Chat's, so its own screen shows the same. Group volumes, shares and what muted rows go back
to are in `config/sneakyvoicemixer.json` (SneakyVoiceMixer's file, so its volumes carry over). A grouped slider moved in
voice chat's own screen keeps its new volume (in a muted group it is put back); at any other time this mod's values win.

The menu reaches voice chat's screens and volumes through its internal classes (checked with 2.6.28; all of it in
`voice/SvcReflection.java`). What another version doesn't have is greyed out; the rest works.

## Less memory for resource packs

Works on every server and by itself. Measured on 2026-12-30 on Minecraft 26.4 at the title screen, with that day's production content of
`craftengine-resources` and ModelEngine's pack for the 4,901 live blueprints, 4 GB for Java and the launcher's Java arguments,
on a computer without a graphics card, so graphics memory is counted too:

| | Highest | Java objects in use | Outside Java | Items' sheet | Blocks' sheet |
|---|---|---|---|---|---|
| Without | not loaded after 7 minutes | | | | |
| With models kept packed only once loaded | 10.0 GB | 0.8 GB | 4.5 GB | 16384×16384 | 8192×8192 |
| With all of the below | 5.4 GB | 0.8 GB | 1.2 GB | 2048×2048 | 2048×2048 |

Java takes its 4 GB at once with these arguments, whatever it needs. With 2 GB, which the launcher gives Java on a computer with 8 GB, the packs load too, with
3.1 GB at the highest. Loading is a quarter faster than in the second row.

- **Font images** are let go once their letters are measured. The PNG stays, once for all fonts that use it, and is
  decoded again when a letter is drawn for the first time. Copies on the graphics card are kept up to 32 MB together.
- **Font tables** take what their letters need, not 17 KB per image.
- **Font textures**: Minecraft gives every font a texture of 256 KB for the box of a missing letter, also when nobody sees
  the font. Fonts share that one, and get their own with their first letter.
- **Item models** (26.3 and later) are kept packed, at about a fifth of their size, and unpacked when first drawn. Places
  that name the same model share it. Unpacked ones go again when Java runs short of memory. The boxes they are made from
  are packed as soon as they are read (`PackedElements`): with 100,000 models those alone filled 2 GB while loading.
- **Freed memory** goes back to the computer once the loading screen is gone. Minecraft's memory library would keep it.

**The items' sheet** (26.4, `relief/sheet`). Minecraft puts the textures of all items on one sheet, 16384×16384 or 1 GB with LoM's packs, and
every frame of the moving ones beside it, another 470 MB. With the mod the sheet starts at 2048×2048 and holds what has been seen:

- Models are made for the place Minecraft planned for each texture, on a sheet that is never made. `PackedQuads` asks
  `Places` for the real place when a model is drawn, and again when the sheet has changed.
- A texture comes when an item with it is first drawn: at once if it is small, a moment later from another thread if it
  is large. Icons in menus, which Minecraft draws once and keeps, are drawn again until all their textures are there.
- When there is no room the sheet is made again between two frames, without textures nobody has seen for 5 minutes, and larger
  if that isn't enough. If nothing helps, textures unseen for 1 minute go, then for 5 seconds.
- Frames of moving textures exist while somebody sees them and 20 seconds longer. All count from the same moment, so
  textures that belong together keep step.
- ModelEngine's textures, which Minecraft puts on the blocks' sheet, are on this one too. A model that uses both
  ModelEngine's and block textures can't be made then; none of LoM's does.
- A picture is decoded while loading only to see where it is clear (`AlphaBits`), and again when it comes onto the sheet.

Before 26.4 the sheet is Minecraft's, and pictures are let go once they are on the graphics card. If something reads one
later, it is decoded from its pack again. Blocks keep theirs, because map mods read them while playing.

**Item textures** (Settings, off unless the player picks it) is for computers short of graphics memory all the same. *Smaller* halves about two thirds of the
large item textures when they come onto the sheet, *Smallest* nearly all of them and most of ModelEngine's. Those that suffer least are halved, judged by their worst spots
(`Halves.damage`): letters a pixel thick are lost when halved, large lettering isn't. None is halved twice, and none
of 32×32 or less at all. So Smaller leaves small text alone, and with Smallest some of it gets rough and creatures lose fine
detail such as eyes. Before 26.4 it halves until Minecraft's sheet is a power of two smaller. The packs load again when the menu closes.

To compare: `-Dsneakyav.sheet=vanilla`, `-Dsneakyav.fonts=vanilla`, `-Dsneakyav.sprites=vanilla` and `-Dsneakyav.models=vanilla` in the launcher's Java
arguments switch these off.

## Creatures

On a server with SneakyAV the mod draws ModelEngine's creatures itself (26.4 only, `client/model`, channel `sneakyav:models`). The server
sends each model once and then only what a creature plays, instead of every part's place 20 times a second.

- The server offers a model by its hash when a creature that has it is near. `ModelLibrary` looks in memory, then on disk
  (`ModelStore`, at most 640 MB, the longest unused go first), then downloads it (`ModelSource`), then asks for it through the game connection.
  Everything is checked against its hash. Only once it is ready does the mod say so, and until then the server sends ModelEngine's parts.
- Downloads come only from the resource packs' host over HTTPS, or a host in `-Dsneakyav.allowedHosts=`. After three without an answer
  the rest of that session goes through the game connection.
- In memory models take at most 384 MB. One not used for 2 minutes goes when space gets short, and the server is told.
- Each creature is drawn at an entity the server names, in place of what that entity shows (`Creature`), so it moves with whatever carries it.
  `Pose` works out the bones for the frame being drawn, from the same animations ModelEngine plays.
- If a creature can't be drawn, the mod says so and gets ModelEngine's parts back.
- Settings, "Download creatures: Off" goes back to ModelEngine's parts for all of them.

## Other mods

Tried on 26.4 with the packs LoM uses, with and without the items' sheet: the same pictures, apart from what moves.

| With | How |
|---|---|
| Sodium 0.9.4, Iris 1.12.5, also on Vulkan | shader packs: Complementary Reimagined, BSL, MakeUp |
| Sodium Extra, Reese's Sodium Options, Lithium, FerriteCore, ImmediatelyFast, EntityCulling, More Culling, Continuity, Entity Model Features, Entity Texture Features, BadOptimizations, Krypton, Dynamic FPS, 3D Skin Layers, Not Enough Animations, Zoomify | all at once, with Sodium and Iris |
| Distant Horizons, Xaero's Minimap and World Map, AppleSkin, C2ME, Simple Voice Chat | all at once |
| Voxy 0.2.21 with Sodium | on 26.3, as Voxy has nothing newer; it refuses to start with Iris 1.12 |

Where a mod needs help:

- **Iris** asks Minecraft how large a sheet is and shader packs light by it, so `ShaderPacks` tells it about the items' sheet. Shine
  and bump textures that a pack has for items aren't used. What throws shadows is drawn apart from the frame, without Fabric's
  event: `iris/mixin` adds the creatures there. Screens throw none unless they hang on maps.
- **Sodium** draws only moving textures that were asked for since the last tick; `ItemSheet.next` asks for each.
- **Sodium Extra** notes the texture of each moving one where Minecraft makes it, so ours go on outside of Minecraft's list. Its switch
  for all animations is followed (`SodiumExtra`).

All of these are found by name while the game runs. If one has changed, a warning is in the log and only that part is lost.

## Build

Java 25:

```
./gradlew build
```

The jar is `build/libs/sneakyavclient-<version>.jar`. It is built against 26.4 (Loom 1.19.7 and Gradle 9.8, set in
`build.gradle` and the wrapper) and runs on 26.2 to 26.4 (`fabric.mod.json`: `>=26.2 <26.5-`). Minecraft 26.x isn't
obfuscated, so the same audio classes work on each; compiling them against each version gives byte-identical classes.
What does differ between these versions is handled at run time: the drawing methods (`Canvas`), key and mouse button
codes (looked up by name, never the constants) and the folder dialog. The audio side's two mixins (`audio/mixin/`) are
for hearing from the player's head. The video module is off below 26.4 ([VIDEO.md](VIDEO.md#where-it-runs)).

A build against 26.4 alone doesn't notice audio code using something the older versions lack. Check that by compiling
against them; for another version than 26.4 the build leaves the video sources out and makes no jar:

```
./gradlew compileJava -Pminecraft_version=26.2 -Pfabric_api_version=0.156.0+26.2
./gradlew compileJava -Pminecraft_version=26.3 -Pfabric_api_version=0.169.4+26.3
```

Check a new version the same way before widening the range. If the audio side ever needs different code, build one jar
per version from branches with their own `minecraft_version` and range.
