#!/usr/bin/env bash
# Builds the dav1d decoder library the mod bundles, from the release tarball (checked against its SHA-256).
#   natives/build_dav1d.sh linux-x64                 native build on a Linux x86-64 box (what is in git)
#   natives/build_dav1d.sh windows-x64               cross build with mingw-w64 (x86_64-w64-mingw32-gcc on PATH)
#   natives/build_dav1d.sh linux-arm64               cross build with aarch64-linux-gnu-gcc on PATH
#   natives/build_dav1d.sh macos-arm64|macos-x64     native build on a Mac (Xcode command line tools)
# Needs meson + ninja (pip install meson ninja into a venv) and nasm 2.14+ for x86-64 asm (NASM=... to override).
# Writes natives/<platform>/<library>; the Gradle build lists it with its SHA-256 in the jar's natives.properties.
set -euo pipefail
cd "$(dirname "$0")"
PLAT="${1:?platform: linux-x64 | linux-arm64 | windows-x64 | macos-arm64 | macos-x64}"
V=1.5.5
SHA=ca96b1d0ba3f01f55de7231d775892b64994ba061aaeeaaa4f662a390b3abf9e   # dav1d-1.5.5.tar.xz, checked below
# every step its own command, so set -e stops on any failure (in an && list only the last one counts)
B=build
mkdir -p "$B"
cd "$B"
[ -f dav1d-$V.tar.xz ] || curl -sSLO https://downloads.videolan.org/pub/videolan/dav1d/$V/dav1d-$V.tar.xz
echo "$SHA  dav1d-$V.tar.xz" | shasum -a 256 -c - >/dev/null || { echo "tarball hash mismatch (update SHA only after checking the release)" >&2; exit 1; }
# the checked tarball, extracted fresh every build: a tree left from before is never trusted. Its folder keeps the
# release's name: the compiler sees it (relative to the build folder) and it goes into the library's build ID, so the
# same name and -ffile-prefix-map (for absolute paths) make the library the same bytes wherever it is built
SRC=dav1d-$V
rm -rf "$SRC"
mkdir "$SRC"
tar xf dav1d-$V.tar.xz -C "$SRC" --strip-components=1
CROSS=()
case $PLAT in  # ARCH: what `file` (or lipo -archs on a Mac) must say about the library
  linux-x64) ARCH="ELF 64-bit LSB shared object, x86-64" ;;
  linux-arm64) ARCH="ELF 64-bit LSB shared object, ARM aarch64"; CROSS=(--cross-file $SRC/package/crossfiles/aarch64-linux.meson) ;;
  windows-x64) ARCH="PE32+ executable (DLL)*x86-64"; CROSS=(--cross-file $SRC/package/crossfiles/x86_64-w64-mingw32.meson) ;;
  macos-arm64) ARCH=arm64 ;;
  macos-x64) ARCH=x86_64 ;;
  *) echo "unknown platform $PLAT" >&2; exit 1 ;;
esac
export MACOSX_DEPLOYMENT_TARGET=12.0   # or it would only load on the builder's macOS and newer
rm -rf out-$PLAT
# Decoder only, release, asm on (the C-only build is 4x slower), LTO, no tools/tests/examples.
meson setup out-$PLAT $SRC ${CROSS[@]+"${CROSS[@]}"} -Dc_args="-ffile-prefix-map=$PWD=." --buildtype=release -Denable_asm=true -Denable_tools=false \
  -Denable_tests=false -Denable_examples=false -Ddefault_library=shared -Db_lto=true >/dev/null
nice -n 10 ninja -C out-$PLAT -j2 >/dev/null
# stripped into the build folder, checked, and only then staged under natives/<platform>
S=stage-$PLAT
rm -rf "$S"
mkdir "$S"
case $PLAT in
  linux-x64) LIB=libdav1d.so.7; strip -o $S/$LIB out-$PLAT/src/libdav1d.so.7.0.0 ;;
  linux-arm64) LIB=libdav1d.so.7; aarch64-linux-gnu-strip -o $S/$LIB out-$PLAT/src/libdav1d.so.7.0.0 ;;
  windows-*) LIB=dav1d.dll   # meson's name for it differs (libdav1d-7.dll, libdav1d.dll, dav1d.dll): there must be one
             BUILT=(out-$PLAT/src/*dav1d*.dll)
             [ ${#BUILT[@]} = 1 ] && [ -f "${BUILT[0]}" ] || { echo "expected one DLL, got ${BUILT[*]}" >&2; ls out-$PLAT/src >&2; exit 1; }
             x86_64-w64-mingw32-strip -o $S/$LIB "${BUILT[0]}" ;;
  macos-*) LIB=libdav1d.7.dylib
           cp out-$PLAT/src/$LIB $S/$LIB
           strip -x $S/$LIB
           codesign -s - -f $S/$LIB ;;   # ad-hoc signature: enough for Apple Silicon to load it
esac
case $PLAT in
  macos-*) GOT="$(lipo -archs $S/$LIB)"; [ "$GOT" = "$ARCH" ] ;;
  *) GOT="$(file -b $S/$LIB)"; [[ "$GOT" == $ARCH* ]] ;;
esac || { echo "built $LIB is for the wrong architecture: $GOT (want $ARCH for $PLAT); nothing staged" >&2; exit 1; }
if [ "$PLAT" = windows-x64 ]; then   # nothing a player's Windows doesn't have, such as MinGW's own runtime
  MORE="$(x86_64-w64-mingw32-objdump -p $S/$LIB | sed -n 's/^.*DLL Name: //p' | grep -viE '^(kernel32|msvcrt|api-ms-win-crt-.*)\.dll$' || true)"
  [ -z "$MORE" ] || { echo "built $LIB needs $MORE; nothing staged" >&2; exit 1; }
fi
mkdir -p ../$PLAT
mv $S/$LIB ../$PLAT/$LIB
ls -l ../$PLAT/
