#!/usr/bin/env bash
set -Eeuo pipefail

# Build static and shared libxml2 Android arm64-v8a dependencies using the NDK.
# Usage: ANDROID_NDK_HOME=/path/to/ndk tools/build-libxml2-android.sh [prefix]
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
API="${ANDROID_API:-23}"
PREFIX="${1:-$PWD/build/android-arm64/libxml2}"
WORK="${TMPDIR:-/tmp}/libxml2-android-arm64-build"
VERSION="2.13.5"
URL="https://download.gnome.org/sources/libxml2/2.13/libxml2-${VERSION}.tar.xz"

[[ -n "$NDK" && -d "$NDK/toolchains/llvm/prebuilt" ]] || {
  echo "ANDROID_NDK_HOME must point to an installed Android NDK." >&2; exit 64;
}
NDK="$(cd "$NDK" && pwd)"
HOST_TAG=""
for tag in linux-x86_64 darwin-x86_64 darwin-arm64; do
  if [[ -d "$NDK/toolchains/llvm/prebuilt/$tag" ]]; then HOST_TAG="$tag"; break; fi
done
[[ -n "$HOST_TAG" ]] || { echo "No supported NDK host toolchain found." >&2; exit 69; }

TC="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
SYSROOT="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/sysroot"
TARGET="aarch64-linux-android"
export CC="$TC/${TARGET}${API}-clang"
export AR="$TC/llvm-ar"
export RANLIB="$TC/llvm-ranlib"
export STRIP="$TC/llvm-strip"
export CFLAGS="-O2 -fPIC"
export CPPFLAGS="--sysroot=$SYSROOT"
export LDFLAGS="--sysroot=$SYSROOT"

rm -rf "$WORK"
mkdir -p "$WORK/src" "$PREFIX"
curl -fL --retry 3 "$URL" -o "$WORK/libxml2.tar.xz"
tar -xJf "$WORK/libxml2.tar.xz" -C "$WORK/src" --strip-components=1
cd "$WORK/src"

./configure \
  --host="$TARGET" \
  --build=x86_64-pc-linux-gnu \
  --prefix="$PREFIX" \
  --enable-static \
  --disable-shared \
  --without-python \
  --without-zlib \
  --without-lzma \
  --without-iconv \
  --without-threads \
  --without-http \
  --without-ftp \
  --with-minimum

make -j"$(getconf _NPROCESSORS_ONLN)"
make install

test -s "$PREFIX/lib/libxml2.a"
test -s "$PREFIX/lib/libxml2.so"
test -s "$PREFIX/include/libxml2/libxml/parser.h"
file "$PREFIX/lib/libxml2.a"
file "$PREFIX/lib/libxml2.so"
echo "Android arm64 static+shared libxml2 installed: $PREFIX"
