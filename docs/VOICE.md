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

- `MicInput` the microphone through OpenAL, `MicChain` volume, voice activation or key, and Opus (Concentus, pure Java, 32 kbit/s).
- `VoiceLink` the encrypted connection: UDP, and the game connection while UDP doesn't get through.
- `JitterBuffer` puts packets in order, waits as briefly as the connection allows, and fills in lost ones.
- `VoicePlayer` plays everyone from where they stand, on its own thread and sound context.
- `VoiceClient` ties them together. `VoiceScreen`, `VoiceKeys` and `VoiceIcon` are what the player sees.

Not there yet: noise suppression, a volume per player, and sound through walls.

## Testing without a microphone

`-Dsneakyav.voice.mic=<file.wav>` plays a 48 kHz mono 16-bit recording as the microphone, over and over.
