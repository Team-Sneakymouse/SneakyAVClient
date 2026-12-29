# How voice chat works

Our own voice chat, for servers that run SneakyAV. On other servers nothing of it runs, and Simple Voice Chat works as
before. The server half and the protocol are described in SneakyAV's README; the protocol classes are the same files in
both repos.

## The microphone, and who can hear it

- It is **off on every server until the player turns it on there** (audio menu, or the mute key). Which servers those are
  is kept in `config/sneakyavclient-voice.properties`, by the address connected to: a server that sends the player on to
  another one doesn't pass the permission along. The player is told in chat when a server has voice chat.
- It is open only while it can be heard: connected, turned on and not muted. The voice settings open it too, for the level
  meter, but nothing of that is sent.
- An icon at the bottom left shows it: struck out = off, grey = on, green = being sent.
- Vanished staff are heard nearby only by those who can see them, and have a ghost beside that icon. If they let everyone
  hear them (`/vanishvoice`), it becomes a flashing orange sign that says so. The server decides both.
- Voice goes only to the address the game is connected to (or a host in `-Dsneakyav.allowedHosts`), whatever the server
  says. If that doesn't work it goes through the game connection.

## Microphone test

Audio menu, "Voice settings and microphone test...", "Test microphone". It records 5 seconds, plays them back to the
player alone and says whether that was too quiet, too loud or good. The recording stays in memory, is never sent or
saved, and is gone after it played. While the test runs, the player isn't sent either.

## The parts (`client/voice`)

- `MicInput` the microphone through OpenAL, `Denoiser` takes the noise out, `MicChain` volume, voice activation or key, and Opus (Concentus, pure Java, 32 kbit/s).
- `VoiceLink` the encrypted connection: UDP, and the game connection while UDP doesn't get through.
- `JitterBuffer` puts packets in order, waits as briefly as the connection allows, and fills in lost ones.
- `VoicePlayer` plays everyone from where they stand, on its own thread and sound context. How loud: Minecraft's Master Volume
  times "Everyone's voices" times the player's own volume, the last two 0 to 200%. The microphone test follows Master too.
- `VoiceClient` ties them together. `VoiceScreen`, `VoiceKeys` and `VoiceIcon` are what the player sees.

## For our other client mods (`client/api`)

`VoiceAddons.use(...)` sets a `VoiceAddon`: it can hold the microphone open with a key of its own, mark or keep back what is
sent, and take the player's own words, as they come out of somebody else, instead of them being played. SneakyShadowDancing's
partner key and stream echo work through it. It can't get around the player's mute. `HeldKey` keeps a talk key held with an
inventory or a menu open, for our own keys too; one pressed while typing is a letter.

- `VoicePlayers` gives the audio menu's Players tab everyone's volume and level (`PlayerVolumes`, which Simple Voice Chat
  has too, for servers with that).

Not there yet: sound through walls, and room echo.

## Noise suppression

`Denoiser` is RNNoise 0.1 in Java, with its trained network in `assets/sneakyavclient/rnnoise.bin`: the numbers of the original's
`rnn_data.c` (commit 6cbfd53), one byte each, layer by layer as weights, recurrent weights, bias. Its sound is the original's to a rounding error, which
`DenoiserTest` checks. It costs about 0.5 ms per 20 ms frame and delays the voice by 10 ms. It is on unless the player turns
it off in the voice settings (it takes music for noise), and works before the microphone's volume and the level that counts as speaking, so
the meter and the microphone test show what others hear.

## Testing without a microphone

`-Dsneakyav.voice.mic=<file.wav>` plays a 48 kHz mono 16-bit recording as the microphone, over and over.
