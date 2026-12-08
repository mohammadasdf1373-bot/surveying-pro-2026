#!/usr/bin/env bash
set -Eeuo pipefail

# Cross-build pinned LibreDWG for Android arm64-v8a.
# Usage: ANDROID_NDK_HOME=/path/to/ndk bash tools/build-libredwg-android.sh [prefix]
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
API="${ANDROID_API:-23}"
PREFIX="${1:-$PWD/build/libredwg-android-arm64}"
WORK="${TMPDIR:-/tmp}/libredwg-android-arm64-build"
LIBREDWG_COMMIT="97c7225596c17430b82fd0161e7eff6beb5b1034"

if [[ -z "$NDK" || ! -d "$NDK/toolchains/llvm/prebuilt" ]]; then
  echo "Set ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) to an installed Android NDK." >&2
  exit 64
fi
NDK="$(cd "$NDK" && pwd)"
mkdir -p "$PREFIX"
PREFIX="$(cd "$PREFIX" && pwd)"

HOST_TAG=""
for candidate in linux-x86_64 darwin-x86_64 darwin-arm64; do
  if [[ -d "$NDK/toolchains/llvm/prebuilt/$candidate" ]]; then
    HOST_TAG="$candidate"
    break
  fi
done
[[ -n "$HOST_TAG" ]] || { echo "No supported NDK host toolchain found." >&2; exit 69; }

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
TC="$TOOLCHAIN/bin"
SYSROOT="$TOOLCHAIN/sysroot"
TARGET="aarch64-linux-android"
CC="$TC/${TARGET}${API}-clang"
[[ -x "$CC" ]] || { echo "Missing compiler: $CC" >&2; exit 69; }
[[ -d "$SYSROOT/usr/include" ]] || { echo "Missing NDK sysroot: $SYSROOT" >&2; exit 69; }

PKG_CONFIG_BIN="$(command -v pkg-config || true)"
[[ -n "$PKG_CONFIG_BIN" ]] || {
  echo "pkg-config is required on the build host (install pkg-config)." >&2
  exit 69
}

# pkg-config executes on the host, but resolves .pc metadata only from the
# Android target prefix and NDK sysroot. PKG_CONFIG_PATH is intentionally empty.
export PKG_CONFIG="$PKG_CONFIG_BIN"
export PKG_CONFIG_SYSROOT_DIR="$SYSROOT"
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$SYSROOT/usr/lib/$TARGET/$API/pkgconfig:$SYSROOT/usr/lib/pkgconfig:$SYSROOT/usr/share/pkgconfig"
export PKG_CONFIG_PATH=""
# Leave these unset: pkg-config treats their presence as permission to emit system flags.
unset PKG_CONFIG_ALLOW_SYSTEM_CFLAGS PKG_CONFIG_ALLOW_SYSTEM_LIBS

rm -rf "$WORK"
mkdir -p "$WORK"
git init "$WORK/src"
git -C "$WORK/src" remote add origin https://github.com/LibreDWG/libredwg.git
git -C "$WORK/src" fetch --depth 1 origin "$LIBREDWG_COMMIT"
git -C "$WORK/src" checkout --detach FETCH_HEAD
cd "$WORK/src"
rm -rf .git

# The pinned release's autogen script attempts a git submodule update.
# Supply the small jsmn header directly for this source snapshot.
python3 - <<'PY'
from pathlib import Path
import re
p = Path("autogen.sh")
s = p.read_text()
pattern = r"if\n[ \t]+command -v git &\n[ \t]+>/dev/null\nthen\n[ \t]+git submodule update --init --recursive\nelse\n[ \t]+curl [^\n]+\nfi"
replacement = "mkdir -p jsmn\ncurl -fsSL https://raw.githubusercontent.com/zserge/jsmn/master/jsmn.h -o jsmn/jsmn.h"
s, count = re.subn(pattern, replacement, s, count=1)
if count != 1:
    raise SystemExit("Unexpected LibreDWG autogen.sh submodule block")
p.write_text(s)
PY

sh ./autogen.sh

export CC
export AR="$TC/llvm-ar"
export RANLIB="$TC/llvm-ranlib"
export STRIP="$TC/llvm-strip"
export CFLAGS="-O2 -fPIC"
export CPPFLAGS="--sysroot=$SYSROOT"
export LDFLAGS="--sysroot=$SYSROOT"

# configure.ac at the pinned commit does not define --without-pcre2,
# --without-libxml2, --without-libiconv, or --without-zlib options.
# PCRE2 and libxml2 are optional AC_CHECK_LIB integrations. Force those
# optional probes off for the first standalone parser smoke build.
export ac_cv_lib_pcre2_8_pcre2_config_8=no
export ac_cv_lib_pcre2_16_pcre2_config_16=no
export ac_cv_lib_xml2_newXMLEntity=no

if ! ./configure \
  --host="$TARGET" \
  --build="$(./build-aux/config.guess)" \
  --prefix="$PREFIX" \
  --disable-shared \
  --enable-static \
  --disable-bindings \
  --disable-python \
  --disable-write \
  --disable-json \
  --disable-werror; then
  echo "LibreDWG configure failed; last 50 lines of config.log:" >&2
  tail -n 50 config.log >&2 || true
  exit 1
fi

# Print the tail on successful configure too, so CI logs preserve the
# final feature/header/library checks for diagnosing a later compile failure.
echo "---- config.log (last 50 lines after configure) ----"
tail -n 50 config.log

# Audit configure's recorded pkg-config setup and validate all configured roots.
[[ -s config.log ]] || { echo "configure did not produce config.log" >&2; exit 70; }
{
  echo "PKG_CONFIG=$PKG_CONFIG"
  echo "PKG_CONFIG_SYSROOT_DIR=$PKG_CONFIG_SYSROOT_DIR"
  echo "PKG_CONFIG_LIBDIR=$PKG_CONFIG_LIBDIR"
  echo "---- config.log pkg-config references ----"
  grep -iE 'pkg.config|PKG_CONFIG' config.log || true
} > "$WORK/pkg-config-audit.txt"

[[ "$PKG_CONFIG_SYSROOT_DIR" == "$SYSROOT" ]] || {
  echo "pkg-config sysroot mismatch: $PKG_CONFIG_SYSROOT_DIR" >&2
  exit 70
}
case ":$PKG_CONFIG_LIBDIR:" in
  *":$PREFIX/lib/pkgconfig:"*) ;;
  *) echo "Target PREFIX pkg-config directory is missing." >&2; exit 70 ;;
esac
case ":$PKG_CONFIG_LIBDIR:" in
  *":$SYSROOT/usr/lib/pkgconfig:"*) ;;
  *) echo "Android sysroot pkg-config directory is missing." >&2; exit 70 ;;
esac

# If optional target .pc metadata exists, reject any resolution outside the
# Android sysroot or the target install prefix (in particular host /usr/lib).
for package in libxml-2.0 libpcre2; do
  if "$PKG_CONFIG" --exists "$package"; then
    pcdir="$("$PKG_CONFIG" --variable=pcfiledir "$package")"
    case "$pcdir" in
      "$PREFIX"/*|"$SYSROOT"/*) ;;
      *)
        echo "Host pkg-config contamination: $package resolved from $pcdir" >&2
        cat "$WORK/pkg-config-audit.txt" >&2
        exit 70
        ;;
    esac
  fi
done

make V=1 -j"$(getconf _NPROCESSORS_ONLN)"
make install

echo "Android arm64 LibreDWG installed at: $PREFIX"
echo "pkg-config audit: $WORK/pkg-config-audit.txt"
