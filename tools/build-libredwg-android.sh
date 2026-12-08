#!/usr/bin/env bash
set -Eeuo pipefail
NDK="\${ANDROID_NDK_HOME:-\${ANDROID_NDK_ROOT:-}}"
API="\${ANDROID_API:-23}"
PREFIX="\${1:-$PWD/build/libredwg-android-arm64}"
WORK="\${TMPDIR:-/tmp}/libredwg-android-arm64-build"
if [[ -z "$NDK" || ! -d "$NDK/toolchains/llvm/prebuilt" ]]; then
 echo "Set ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) to an installed Android NDK." >&2; exit 64
fi
HOST_TAG=""
for candidate in linux-x86_64 darwin-x86_64 darwin-arm64; do
 if [[ -d "$NDK/toolchains/llvm/prebuilt/$candidate" ]]; then HOST_TAG="$candidate"; break; fi
done
[[ -n "$HOST_TAG" ]] || { echo "No supported NDK host toolchain found." >&2; exit 69; }
TC="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
CC="$TC/aarch64-linux-android\${API}-clang"
[[ -x "$CC" ]] || { echo "Missing compiler: $CC" >&2; exit 69; }
rm -rf "$WORK"; mkdir -p "$WORK"
git clone --depth 1 --branch 0.13.3 https://github.com/LibreDWG/libredwg.git "$WORK/src"
cd "$WORK/src"
rm -rf .git
python3 - <<'PY'
from pathlib import Path
p = Path("autogen.sh")
s = p.read_text()
old = """if
    command -v git &
    >/dev/null
then
    git submodule update --init --recursive
else
    curl https://raw.githubusercontent.com/zserge/jsmn/master/jsmn.h -o jsmn/jsmn.h
fi"""
new = """mkdir -p jsmn
curl -fsSL https://raw.githubusercontent.com/zserge/jsmn/master/jsmn.h -o jsmn/jsmn.h"""
if old not in s:
    raise SystemExit("Unexpected LibreDWG autogen.sh submodule block")
p.write_text(s.replace(old, new, 1))
PY
sh ./autogen.sh
export CC AR="$TC/llvm-ar" RANLIB="$TC/llvm-ranlib" STRIP="$TC/llvm-strip"
export CFLAGS="-O2 -fPIC"
export CPPFLAGS=""
export PKG_CONFIG=/bin/false
export PKG_CONFIG_LIBDIR="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/sysroot/usr/lib/aarch64-linux-android/$API/pkgconfig"
./configure --host=aarch64-linux-android --build="$(./build-aux/config.guess)" \
 --prefix="$PREFIX" --disable-shared --enable-static --disable-bindings \
 --disable-write --disable-dxf --disable-json --disable-python
make -j"$(getconf _NPROCESSORS_ONLN)"
make install
echo "Android arm64 LibreDWG installed at: $PREFIX"
