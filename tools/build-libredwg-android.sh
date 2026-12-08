#!/usr/bin/env bash
set -Eeuo pipefail

# Build LibreDWG 0.13.3 as a static Android arm64-v8a library.
# Requires static Android libxml2 already installed by build-libxml2-android.sh.
# Usage: ANDROID_NDK_HOME=/path/to/ndk tools/build-libredwg-android.sh PREFIX LIBXML2_PREFIX
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
API="${ANDROID_API:-23}"
PREFIX="${1:?Usage: $0 LIBREDWG_PREFIX LIBXML2_PREFIX}"
XML_PREFIX="${2:?Usage: $0 LIBREDWG_PREFIX LIBXML2_PREFIX}"
WORK="${TMPDIR:-/tmp}/libredwg-android-arm64-build"
COMMIT="97c7225596c17430b82fd0161e7eff6beb5b1034"

[[ -n "$NDK" && -d "$NDK/toolchains/llvm/prebuilt" ]] || {
  echo "ANDROID_NDK_HOME must point to an installed Android NDK." >&2; exit 64;
}
[[ -s "$XML_PREFIX/lib/libxml2.a" ]] || { echo "Android libxml2.a not found in $XML_PREFIX" >&2; exit 66; }
NDK="$(cd "$NDK" && pwd)"
PREFIX="$(mkdir -p "$PREFIX" && cd "$PREFIX" && pwd)"
XML_PREFIX="$(cd "$XML_PREFIX" && pwd)"

HOST_TAG=""
for tag in linux-x86_64 darwin-x86_64 darwin-arm64; do
  if [[ -d "$NDK/toolchains/llvm/prebuilt/$tag" ]]; then HOST_TAG="$tag"; break; fi
done
[[ -n "$HOST_TAG" ]] || { echo "No supported NDK host toolchain found." >&2; exit 69; }

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
TC="$TOOLCHAIN/bin"
SYSROOT="$TOOLCHAIN/sysroot"
TARGET="aarch64-linux-android"
export CC="$TC/${TARGET}${API}-clang"
export AR="$TC/llvm-ar"
export RANLIB="$TC/llvm-ranlib"
export STRIP="$TC/llvm-strip"
export CFLAGS="-O2 -fPIC"
export CPPFLAGS="--sysroot=$SYSROOT -I$XML_PREFIX/include/libxml2"
export LDFLAGS="--sysroot=$SYSROOT -L$XML_PREFIX/lib"
export LIBS="-lxml2"

command -v pkg-config >/dev/null || { echo "pkg-config is required." >&2; exit 69; }
export PKG_CONFIG="$(command -v pkg-config)"
export PKG_CONFIG_LIBDIR="$XML_PREFIX/lib/pkgconfig"
export PKG_CONFIG_PATH="$XML_PREFIX/lib/pkgconfig"
unset PKG_CONFIG_ALLOW_SYSTEM_CFLAGS PKG_CONFIG_ALLOW_SYSTEM_LIBS

XML_PC="$(pkg-config --variable=pcfiledir libxml-2.0)"
case "$XML_PC" in "$XML_PREFIX"/*) ;; *) echo "Refusing host libxml2 metadata: $XML_PC" >&2; exit 70;; esac
pkg-config --cflags --libs libxml-2.0

rm -rf "$WORK"
mkdir -p "$WORK"
git init "$WORK/src"
git -C "$WORK/src" remote add origin https://github.com/LibreDWG/libredwg.git
git -C "$WORK/src" fetch --depth 1 origin "$COMMIT"
git -C "$WORK/src" checkout --detach FETCH_HEAD
cd "$WORK/src"
rm -rf .git

python3 - <<'PY'
from pathlib import Path
import re
p = Path("autogen.sh")
s = p.read_text()
pattern = r"if\n[ \t]+command -v git &\n[ \t]+>/dev/null\nthen\n[ \t]+git submodule update --init --recursive\nelse\n[ \t]+curl [^\n]+\nfi"
replacement = "mkdir -p jsmn\ncurl -fsSL https://raw.githubusercontent.com/zserge/jsmn/master/jsmn.h -o jsmn/jsmn.h"
s, count = re.subn(pattern, replacement, s, count=1)
if count != 1:
    raise SystemExit("Unexpected pinned LibreDWG autogen.sh submodule block")
p.write_text(s)
PY

sh ./autogen.sh

./configure \
  --host="$TARGET" \
  --build=x86_64-pc-linux-gnu \
  --prefix="$PREFIX" \
  --disable-shared \
  --enable-static \
  --disable-bindings \
  --disable-python \
  --disable-werror

make V=1 -j"$(getconf _NPROCESSORS_ONLN)"
make install

test -s "$PREFIX/lib/libredwg.a" || test -s "$PREFIX/lib/libredwg.la" || test -s "$PREFIX/lib/libredwg.so"
"$TC/llvm-nm" -g --defined-only "$PREFIX/lib/libredwg.a" | grep -q 'dwg_write_dxf' || {
  echo "LibreDWG archive does not export dwg_write_dxf; DXF writer must be enabled." >&2
  exit 68
}
# Headers required by the JNI DXF writer API (Bit_Chain + dwg_write_dxf).
mkdir -p "$PREFIX/include/libredwg-internal"
for header in bits.h out_dxf.h common.h config.h; do
  test -s "src/$header" || { echo "Missing LibreDWG internal header: src/$header" >&2; exit 67; }
  cp "src/$header" "$PREFIX/include/libredwg-internal/$header"
done
test -s "$PREFIX/include/dwg.h" || test -s "$PREFIX/include/libredwg/dwg.h"
test -s "$XML_PREFIX/lib/libxml2.a"

echo "LibreDWG static Android build installed: $PREFIX"
echo "Android libxml2 static dependency: $XML_PREFIX/lib/libxml2.a"
