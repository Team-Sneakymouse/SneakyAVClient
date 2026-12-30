# How the video module works

Details for developers. The rest of the mod is in [TECHNICAL.md](TECHNICAL.md).

The video half of SneakyAV, our own audio and video stack: AV1 video on map screens (in place of the map pictures) and
on free quads, sent by the SneakyAV Paper plugin. Players without the mod keep the map pixels.

## Where it runs

The jar runs on Minecraft 26.2 to 26.4, but video is written for 26.4 only. `VideoEntrypoint` starts it there and does
nothing elsewhere, and `VideoMixinPlugin` keeps its mixin (`sneakyavclient.video.mixins.json`) from applying. Both
check the game's version through Fabric Loader and use nothing else of the module (`VideoEntrypointTest`), so none of
its 26.4 code loads on an older game. The log says which: `SneakyAV video: on` or `off`. The mod bundles dav1d for
linux-x64 from git, and for Windows and macOS after `natives/fetch.sh`; without a library for the player's system the
module doesn't offer video (see [natives/README.md](../natives/README.md)).

## Build and test

Built with the rest of the mod ([TECHNICAL.md](TECHNICAL.md#build)). Rebuild the bundled dav1d with
`natives/build_dav1d.sh linux-x64` (see [natives/README.md](../natives/README.md)).

## Layout

```
src/main/java/com/sneakyav/
  protocol/          shared byte for byte with the plugin (AvProtocol, CoreMessage, VideoMessage)
  client/
    VideoEntrypoint  the video module's entry point: starts SneakyAVClient on 26.4 only
    VideoMixinPlugin applies the video mixin on 26.4 only
    SneakyAVClient   payloads, HELLO / WELCOME, clock pings, render hooks
    net/Payloads     the two opaque payload types (sneakyav:core, sneakyav:video): the only Minecraft networking code
    core/ClockSync   server clock from PING / PONG (lowest round trip of the last 16)
    video/           VideoModule (one per client), VideoScreen (one per screen)
      media/         IVF parsing, schedule, LOD, segment sources (HTTP, push), StreamPlayer, limits
      decode/        dav1d through FFM, native loading and checks
      gpu/           plane textures and the YUV → RGB pass into map or quad textures
    mixin/           MapRendererMixin: swaps a bound map's texture
    audio/           the audio side of the mod (TECHNICAL.md)
natives/             dav1d library (linux-x64 only in git), build script, licence
```

A Minecraft update should only touch the video module's Minecraft code (render hooks, payloads, GPU calls, the
mixin). `protocol/`, `media/` and `decode/` don't import Minecraft.

## Protocol

`sneakyav:core`: HELLO (protocol version, mod version, one entry per module with caps and limits), WELCOME
(modules the server turns on), PING / PONG, STATUS (numbers for `/sneakyav status`), RESET (the plugin started
again: drop everything, say HELLO; handled at most once a second, later ones are put off, never dropped).
`sneakyav:video`: SCREEN, PLAY, STOP, SEGMENT (push), WANT (push screens only: rendition or "" = paused; sent when it changes and again every 2 s, as the server may drop one), SHOWING (push screens only: whether its video is on the screen now, so the server can leave out the maps' own pictures; a live picture that hasn't changed for 1.5 s comes off the maps), TRANSPORT_FAILED (with the number of the PLAY it is about), TOKEN
(a fresh origin token), MARK / ACK (push flow control: after the server's MARK the client acks its running count of
SEGMENT bytes with the tag of the chunk that ended there, about every 64 KiB, at each segment's end and within
250 ms of any bytes not acked yet; every chunk counts, for any screen, kept or dropped, and the count belongs to the
connection: dropping screens or changing dimension keeps it, only a new MARK or connection starts it again). Each
chunk's tag is random, so only a client that has the chunks can ack them. WELCOME turns
the video module on only for our protocol and module version (video 2: PLAY and TRANSPORT_FAILED carry a playback number). A RESET put off by the once-a-second limit is
dropped at any new session or phase (join, reconfiguration, disconnect), and HELLO counts as sent only once it went
out. An audio module would add
`sneakyav:audio` and its own HELLO entry. `ProtocolVectorsTest` checks `src/test/resources/protocol-vectors.txt`,
the same file the plugin tests; after changing a message, regenerate it with
`./gradlew test -PwriteVectors=src/test/resources/protocol-vectors.txt` and copy it and `protocol/` to the plugin.

## What a server can make the client do

- Fetch segments only as `http://<host>:<port>/v/<feed>/<version>/<rendition>/<n>.ivf?t=<token>` (nothing else is
  built; the server's token and path name one version of one feed),
  on port 80 or 1024–65535, no redirects, a body that stalls 5 s is cut off. A segment needs a Content-Length
  (so no chunked body) of at most 8 MiB, the protocol's bound on any segment, and nothing past it is read; error
  bodies are never read. All fetches together: at most 16 requests open (a playing screen holds one while it
  decodes), 20 started per second, and 32 MiB/s charged (`-Dsneakyav.httpMiBps`), always before reading: 1 KiB for
  every request as it starts, failed or not, headers beyond that once they are in, and a segment's whole
  Content-Length before its body. Both rates start empty and burst at most a second's worth, so over t seconds at
  most (t + 1) times the rate is charged; TCP/TLS overhead and what the JDK reads ahead on a response it then closes
  aren't. Faster is slowed: segments come late, the player skips. A screen opens at most one segment per quarter
  segment (10–100 ms).
  The host: the address the player joined (numeric); a host name from PLAY only if it resolves to that address,
  checked once, as soon as PLAY comes (two lookups at a time, off the game thread; refused or unresolvable, the
  screen goes and the server gets TRANSPORT_FAILED with one fixed reason, the detail only in the log; a refused
  address or a full lookup queue the same way, and the screen's earlier playback goes too). Segment requests wait for
  that one check and never look a name up themselves; after it the address is used; or a name on `-Dsneakyav.allowedHosts=a,b` (a CDN), fetched by
  name, trusting that host's DNS. Never another numeric address.
- Failures: a segment counts as failed unless it decodes to its end with exactly one picture per unit (refused, cut
  off, stalled 5 s, bad data, empty). An error response or a refused segment is closed on every way out, an
  interrupt while waiting for the rate included. Failures back off (up to 2 s); three in a row, at any time, and the client asks
  for push. HTTP 503 (origin busy) and 429 (over this player's rate) are not failures: it waits as long as `Retry-After`
  says (1–10 s).
- Bitstream: only what the packager makes (SVT-AV1 as it sets it up) reaches dav1d, checked in Java per temporal
  unit: an empty temporal delimiter first; in a segment's first unit (only there, and there always) one sequence
  header right after it; then OBU_FRAMEs (hidden ones first, at most 8) of which only the last is shown, or a lone
  frame header that shows an existing frame. Standalone tile groups, padding, metadata, tile lists, redundant frame
  headers, reserved types, OBU extensions and anything after the shown frame are refused (`Bitstream`; the packager
  checks its output the same way, and `BitstreamTest` runs the checker on two segments it made). Each unit must
  then give exactly one picture from the decoder.
- Decoding: dav1d with one thread, one frame in flight, no film grain output, only the highest layer, and its own
  logger off (errors come back as codes, logged by us, throttled). Before a segment is fed, its sequence header OBU
  is parsed on its own: anything but 8-bit 4:2:0, limited range, BT.709 (or unspecified, shown as 709) no larger
  than the feed's largest rendition is refused. dav1d gets
  its pictures from our allocator (FFM upcalls), which refuses any picture larger than the admitted sequence header
  says (hidden reference frames and frame-size overrides included) and hands out at most 10 pictures of the largest
  size in bytes, each charged with the 63 bytes asked of malloc to align it, the part of the screen's reservation
  that is for them.
- Decode work: at most 1.5 times a screen's frame rate in decoded frames per second, catch-up included (frames shown
  again cost nothing), and 600 a second for all screens together (`-Dsneakyav.decodeFps`; STATUS `decode_paced`
  counts units that waited). Feeds are at most 60 fps (the protocol refuses more). Joining a feed decodes from the
  segment's keyframe only if that catches up within the budget before the segment ends (the frame due is in its
  first third); while catching up it isn't held to the 15-frame lag, only to still reaching the clock before the
  segment ends. Else, and whenever it falls behind, it starts at the next segment's keyframe, which it opens once,
  when it is nearly due; the segment after one that decoded to its end is opened the same way (a short last file
  of a feed doesn't make it open early and again).
- Memory: one budget for GPU textures, decoded frames and decoders of all awake screens
  (`-Dsneakyav.videoMemoryMiB`, default 384: one 4K screen or five 1080p ones), one for pushed segments
  (`-Dsneakyav.pushMemoryMiB`, default 48). A screen reserves its share when it wakes and can't wake without it
  (STATUS `memory_wait`); out of view or beyond 96 blocks for 2 s it sleeps and its player's thread gives the
  decode share back once it has freed everything. Counted at their real sizes: frame buffers, dav1d's pictures (our
  allocator holds them to it), GPU textures and uniform buffers. Estimates: 8 KiB per GPU object for alignment and
  driver bookkeeping (drivers don't say what they use), and dav1d's block state and context (it doesn't report
  them). So STATUS `video_reserved_mib` is what was reserved, not measured. GPU objects are also counted: at most
  4096 textures and buffers for all awake screens (`-Dsneakyav.maxGpuObjects`). Texture ids come from a fixed
  pool of 2048 and are reused (Minecraft keeps a render type per id for good). A pushed segment that grows counts
  its old and new buffer while both exist.
- Rebuilds: each PLAY, changed SCREEN or wake builds a screen's GPU side and player; a screen does that 4 times at
  once, then once per 2 s at most (16 and 2 per second for all screens together), however often the server asks.
  A build is counted only once the memory budget has room for it, and a build that fails gives its count back. New
  or changed SCREENs: 64 at once, then 8 a second (the same one again is free); at most 64 placed. A new PLAY starts
  the level-of-detail state afresh.
- A sleeping screen holds no pushed bytes: its buffers go back to the shared budget when it sleeps, and chunks for it
  are acked but thrown away until a frame finds it visible; it then joins at the next segment that arrives from its start. A
  screen replaced under the same id (a redefined screen, or an HTTP screen falling back to push), however many times
  before a frame, takes over whether the old one was taking push: that follows only the frame's visibility decision
  (in view and near, or not), not waking, so a visible screen waiting for memory (its old player still ending) keeps
  its pushed segments; one not visible then frees them. A PLAY
  whose origin is refused adds no screen; a PLAY with an unknown transport is ignored.
- A pushed segment the server gave up (a later one starts arriving while it is unfinished) ends its reader at once,
  not after the 5 s wait (also when it was pruned meanwhile); the player joins again at the segment the server went on
  to (not counted as a failure). After a slow open (an HTTP fetch), a join or the next segment alike, it catches up from where the clock is then.
- Hold at most 4 pushed segments per screen; at most 16 screens (`-Dsneakyav.maxScreens`). A pushed segment is
  taken in the rendition asked for, else in the one that came: the server picks a segment's rendition from the
  WANT it had when it started sending it, so right after a switch the next one usually comes in the old one.
- Use sizes up to 3840 × 2160 and map screens up to 32 × 32 tiles of at least 16 px, each map once; refuse
  pictures that aren't 8-bit 4:2:0 or are larger than the feed's largest rendition.
  A map belongs to one screen: a SCREEN using a map another screen has is refused (checked through an index of map
  ids, not by scanning every screen). A changed SCREEN for a screen
  that plays starts it again on the new place (with the latest TOKEN). Another dimension (world) drops every screen;
  so does a new configuration phase (a proxy moving the player to another server); the server sends the new
  world's. A screen whose GPU setup fails, or whose prepare, upload, conversion or submit fails 5 times in a row
  (the count resets only once a new frame went all the way: uploaded and converted, and for a quad its geometry
  written; drawing the old texture again doesn't count), stays off until the next PLAY (STATUS `failed`, `gpu_errors`); nothing escapes the render callbacks,
  the quad's deferred geometry included.
- Logs: text from the server is made printable and cut to 160 characters; each kind of line (warnings, WELCOME)
  at most once per 10 s.

## Tuning switches (system properties)

`sneakyav.planeSets` (1–4, default 3: plane textures per screen, a ring so an upload never waits for a frame
still being drawn), `sneakyav.batchUploads` (default true: all uploads, then all conversion passes),
`sneakyav.maxScreens`, `sneakyav.allowedHosts`, `sneakyav.httpMiBps`, `sneakyav.videoMemoryMiB`,
`sneakyav.pushMemoryMiB`, `sneakyav.maxGpuObjects`, `sneakyav.decodeFps`, `sneakyav.dav1d` (path to a dav1d to use instead of the bundled
one).

## Licence

GPL-3.0, as the rest of the mod ([LICENSE](../LICENSE)). Bundled dav1d: BSD-2-Clause
([licenses/DAV1D_BSD-2-Clause.txt](../licenses/DAV1D_BSD-2-Clause.txt), see [natives/README.md](../natives/README.md)).
