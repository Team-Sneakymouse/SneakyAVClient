# Native libraries

The mod decodes AV1 with **dav1d 1.5.5** (VideoLAN, BSD-2-Clause), called through Java 25's FFM API; no JNI glue.
Only `linux-x64/libdav1d.so.7` is in git. The "Natives" workflow builds the Windows and Mac ones from source with
`build_dav1d.sh` and runs the mod's tests with them on each system. **Before a release build run `natives/fetch.sh`**: it
puts those of the last run that passed into `natives/<platform>/` (ignored by git). Without them the build warns, and
the jar plays video on Linux only.
The build lists every library it finds there with its SHA-256 in the jar's `natives/natives.properties`. The mod
checks that hash on the jar bytes and on the extracted file every time it loads, and loads nothing else.

If no library loads for the player's platform (or the hash doesn't match), the mod doesn't offer video in HELLO and
the player sees the vanilla map pixels. Nothing else breaks.

| Platform | How | Library | Size (stripped, asm) | Notes |
|--|--|--|--|--|
| linux-x64 | `natives/build_dav1d.sh linux-x64` on Linux x86-64 | `libdav1d.so.7` | 2.1 MB (0.88 MB in the jar) | in git; sha256 `2cb01df6…`; needs glibc 2.34+ (see below) |
| linux-arm64 | `build_dav1d.sh linux-arm64` with `aarch64-linux-gnu-gcc` / `-strip` on PATH, or natively | `libdav1d.so.7` | ≈0.9 MB (E) | not built yet |
| windows-x64 | `build_dav1d.sh windows-x64` with mingw-w64 (`x86_64-w64-mingw32-gcc`) | `dav1d.dll` | 2.2 MB | by the workflow; the script checks that it needs only Windows' own DLLs |
| macos-arm64 | `build_dav1d.sh macos-arm64` on an Apple Silicon Mac (Xcode CLT) | `libdav1d.7.dylib` | 0.85 MB | by the workflow, for macOS 12 and later; the script signs it ad hoc (`codesign -s -`), which Apple Silicon needs to load it; no Developer ID needed |
| macos-x64 | `build_dav1d.sh macos-x64` on an Intel Mac (or with `--cross-file` for x86_64 on Apple Silicon) | `libdav1d.7.dylib` | ≈1.7 MB (E) | by the workflow, for macOS 12 and later |

What has been checked for linux-x64 (2026-12-17), and what hasn't:

- The file in git is `strip` of the build output in `natives/build/out-linux-x64` (dav1d 1.5.5, built by this script
  on the dev box): stripping that output again gives the same sha256 `2cb01df6d8c78bb9…`. A clean rebuild on another
  machine has not been compared; meson, ninja and nasm versions may change the bytes, and then the new hash goes into
  the jar's `natives.properties` (the build writes it) without anything else to change.
- Its highest glibc symbol version is `GLIBC_2.34` (from the file's version references), hence glibc 2.34+. It has
  been loaded on this box only.
- The struct offsets the mod uses were measured with gcc against the 1.5.5 headers (Dav1dDecoder's class comment), and
  `dav1d_version_api()` must say API 7. The mod's tests decode the fixtures through this library (Dav1dDecoderTest).
- dav1d returns -errno, and its "try again" (EAGAIN) differs by OS: -11 on Linux and Windows (MSVC and mingw), -35 on
  macOS. `Dav1dDecoder` picks it from `os.name` when it loads the library and refuses to load on any other OS. ENOMEM
  and EINVAL are the same on all three. A new platform needs its value added there.
- linux-arm64: not built, not checked; its row is what the script would do.

Sizes marked (E) are estimates from the conda-forge builds of the same version (deflated in a jar: linux-x64 765 KiB,
linux-arm64 356 KiB, macOS x64 673 KiB, macOS arm64 347 KiB, win-x64 717 KiB; all five ≈2.8 MiB in one jar).

Tools: meson and ninja from a venv (`python3 -m venv .venv && .venv/bin/pip install meson ninja`), nasm 2.14+ for
the x86-64 assembly (set `NASM=/path/to/nasm` if it isn't on PATH). The script checks the release tarball's SHA-256,
extracts it into a fresh folder every build, and stages the library only if its architecture (`file`, or `lipo -archs`
on a Mac) is the platform's. The build doesn't depend on where it runs (the source folder keeps the release's name and
`-ffile-prefix-map` hides absolute paths): built from another folder on 2026-12-18 with meson 1.12.1, gcc 15.3.0 and nasm
2.16.03, linux-x64 came out byte for byte the same as the copy in git. Another machine's toolchain may still differ.
Builds run `nice -n 10 ninja -j2`. Don't commit libraries other than linux-x64; the workflow builds them.

## Licences shipped in the jar

- dav1d: BSD-2-Clause, `natives/dav1d-COPYING.txt`, copied to `licenses/DAV1D_BSD-2-Clause.txt`, which goes into the jar's `licenses/`. Its notice
  must stay with every binary distribution of the mod.
- dav1d's x86 assembly is part of dav1d (same licence). The library has no other third-party code linked in.
- libvpx (BSD-3-Clause) is **not** used: VP9 was dropped (AV1 only). If a VP9 fallback ever comes back, ship
  libvpx's LICENSE and PATENTS files the same way.
