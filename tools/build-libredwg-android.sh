#!/usr/bin/env bash
set -Eeuo pipefail

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
API="${ANDROID_API:-23}"
PREFIX="${1:-$PWD/build/libredwg-android-arm64}"
WORK="${TMPDIR:-/tmp}/libredwg-android-arm64-build"

if [[ -z "$NDK" || ! -d "$NDK/toolchains/llvm/prebuilt" ]]; then
  echo "Set ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) to an installed Android NDK." >&2
  exit 64
fi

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
command -v pkg-config >/dev/null 2>&1 || {
  echo "pkg-config is required on the build host (install the pkg-config package)." >&2
  exit 69
}

rm -rf "$WORK"
mkdir -p "$WORK"
git clone --depth 1 --branch 0.13.3 https://github.com/LibreDWG/libredwg.git "$WORK/src"
cd "$WORK/src"
rm -rf .git

python3 - <<'PY'
from pathlib import Path
import re
p = Path("autogen.sh")
s = p.read_text()
pattern = r"if\n[ \t]+command -v git &\n[ \t]+>/dev/null\nthen\n[ \t]+git submodule update --init --recursive\nelse\n[ \t]+curl [^\n]+\nfi"
s, count = re.subn(
    pattern,
    "mkdir -p jsmn\ncurl -fsSL https://raw.githubusercontent.com/zserge/jsmn/master/jsmn.h -o jsmn/jsmn.h",
    s,
    count=1,
)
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
export CPPFLAGS=""

# Use the host pkg-config executable, but restrict every package lookup to
# Android NDK sysroot metadata. Never allow host /usr/lib .pc files to leak in.
export PKG_CONFIG="$(command -v pkg-config)"
export PKG_CONFIG_SYSROOT_DIR="$SYSROOT"
unset PKG_CONFIG_PATH
export PKG_CONFIG_LIBDIR="$SYSROOT/usr/lib/$TARGET/$API/pkgconfig:$SYSROOT/usr/lib/pkgconfig:$SYSROOT/usr/share/pkgconfig"

# These optional libraries are not required for the initial Android probe build.
# AC_CHECK_LIB cache answers prevent configure from enabling host-side optional
# PCRE2/XML2 integrations during cross compilation.
export ac_cv_lib_pcre2_8_pcre2_config_8=no
export ac_cv_lib_pcre2_16_pcre2_config_16=no
export ac_cv_lib_xml2_newXMLEntity=no

./configure --host="$TARGET" --build="$(./build-aux/config.guess)" \
  --prefix="$PREFIX" --disable-shared --enable-static --disable-bindings \
  --disable-write --disable-dxf --disable-json --disable-python --disable-werror

make -j"$(getconf _NPROCESSORS_ONLN)"
make install
echo "Android arm64 LibreDWG installed at: $PREFIX"
