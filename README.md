# SneakyAVClient

A Fabric client mod for the Lords of Minecraft server. It adds an in-game audio menu and plays the server's music and
sounds. The mod is optional: without it you still hear everything through Simple Voice Chat.

## Install

You need:

- Minecraft 26.2 to 26.4 with [Fabric](https://fabricmc.net/use/) (Java 25)
- [Fabric API](https://modrinth.com/mod/fabric-api)
- [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat), for sound, voice and karaoke

Download the jar from [Releases](https://github.com/Team-Sneakymouse/SneakyAVClient/releases) and put it in your
`mods` folder. Remove SneakySoundClient and SneakyVoiceMixer first if you have them: this mod replaces
both, and your settings and volumes carry over.

## Audio menu

Press **V** to open it (the same key as Simple Voice Chat's menu, so it follows your key binding).

- **Audio:** choose your speaker and microphone, mute either, and open voice chat's own settings.
- **Players:** a volume slider for each player, shown with their head and character name.
- **Server sounds:** volume sliders for music, vehicles and other sounds. Each appears once you have heard it.
- **Songs:** downloads, saved songs, headphone delay and music folders.

Drag a slider to set it, or right-click it for 100%. The strip under each slider shows how loud it is right now.
**Heard now** lists only the players and sounds you are hearing.

## Songs on your computer

The server can send you songs that play often, such as district music. Each is downloaded once and then played from your
computer. They are kept in `sneakysendsound-cache` in your game folder, up to 1 GiB, and you can delete them in the
**Songs** tab.

If you already have the exact same file, add its folder in the **Songs** tab and the mod plays it from there.

## Karaoke

You sing along to a track on your own computer, and everyone else hears your voice and the music together. If your
voice is out of time, change the headphone delay in the **Songs** tab.

## More

- [How it works](docs/TECHNICAL.md): playback, limits, settings files, and building for other versions
- Build: `./gradlew build` with Java 25. The jar is in `build/libs`.

## Licence

[GPL-3.0](LICENSE): anyone may use, share and change this mod. If you share a changed version, share its source under the
same licence. The jar includes [JOrbis](https://github.com/ymnk/jorbis) (LGPL) and
[Concentus](https://github.com/lostromb/concentus) (BSD); their licences are in `licenses/`.
