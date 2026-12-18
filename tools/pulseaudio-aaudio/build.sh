#!/bin/sh
# Builds module-aaudio-sink.so for the PulseAudio 13.0 daemon in app/src/main/assets/pulseaudio.tzst.
# usage: NDK=/path/to/android-ndk tools/pulseaudio-aaudio/build.sh <out dir>
# Needs the PulseAudio 13.0 headers (git clone --depth 1 --branch v13.0
# https://gitlab.freedesktop.org/pulseaudio/pulseaudio.git) in PA_SRC (default ./pulseaudio-13.0).
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=${1:?out dir}
PA_SRC=${PA_SRC:-$PWD/pulseaudio-13.0}
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
LIBS="$ROOT/app/src/main/jniLibs/arm64-v8a"

mkdir -p "$OUT/include/pulse"
cat > "$OUT/include/config.h" <<'EOF'
#define PACKAGE "pulseaudio"
#define PACKAGE_VERSION "13.0"
#define GETTEXT_PACKAGE "pulseaudio"
#define HAVE_ATOMIC_BUILTINS 1
#define HAVE_ATOMIC_BUILTINS_MEMORY_MODEL 1
#define HAVE_PTHREAD 1
#define HAVE_SYS_SELECT_H 1
EOF
# module.h only needs the handle type of libltdl
echo 'typedef struct lt__handle *lt_dlhandle;' > "$OUT/include/ltdl.h"
sed -e 's/@PA_MAJOR@/13/; s/@PA_MINOR@/0/; s/@PACKAGE_VERSION@/13.0/; s/@PA_API_VERSION@/12/; s/@PA_PROTOCOL_VERSION@/33/' \
    "$PA_SRC/src/pulse/version.h.in" > "$OUT/include/pulse/version.h"

"$CC" -shared -fPIC -O2 -Wall -Wno-int-conversion -D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__ -DHAVE_CONFIG_H -I"$OUT/include" -I"$PA_SRC/src" \
    -o "$OUT/module-aaudio-sink.so" "$HERE/module-aaudio-sink.c" \
    -L"$LIBS" -lpulsecore-13.0 -lpulsecommon-13.0 -lpulse -laaudio -llog \
    -Wl,-soname,module-aaudio-sink.so
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" "$OUT/module-aaudio-sink.so"
echo "$OUT/module-aaudio-sink.so"
