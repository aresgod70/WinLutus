#!/bin/sh
# Builds 7-Zip's console tool (7zz) for Android arm64 and installs it as
# app/src/main/jniLibs/arm64-v8a/lib7zz.so. The Files tab runs it from the app's
# native library dir (the APK uses legacy packaging, so it is extracted and executable).
#
# Source: the official 7-Zip release (LGPL-2.1 with the unRAR restriction, see License.txt),
# plus cp932-names.patch (decode Shift-JIS archive names; Android's mbstowcs() only knows UTF-8).
#
# Runs from WSL with the Windows NDK (no Linux clang needed):
#   NDK=/mnt/c/Users/<you>/AppData/Local/Android/Sdk/ndk/29.0.14206865 tools/7zip/build-7zz.sh
set -e

VERSION=26.06
TAG=$(echo "$VERSION" | tr -d .)
HERE=$(cd "$(dirname "$0")" && pwd)
OUT="$HERE/../../app/src/main/jniLibs/arm64-v8a/lib7zz.so"
WORK=${WORK:-$(mktemp -d)}
: "${NDK:?set NDK to the Android NDK folder}"

TOOLS="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
EXE=.exe
[ -d "$TOOLS" ] || { TOOLS="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"; EXE=; }

mkdir -p "$WORK/bin" "$WORK/src"
for t in clang clang++; do
    printf '#!/bin/sh\nexec "%s/%s%s" --target=aarch64-linux-android26 "$@"\n' "$TOOLS" "$t" "$EXE" > "$WORK/bin/$t"
    chmod +x "$WORK/bin/$t"
done

cd "$WORK"
curl -fsSLO "https://github.com/ip7z/7zip/releases/download/$VERSION/7z$TAG-src.tar.xz"
tar -xJf "7z$TAG-src.tar.xz" -C src
chmod -R u+w src

# The patch is LF; 7-Zip's sources are CRLF.
sed -i 's/\r$//' src/CPP/Common/StringConvert.cpp
patch -d src -p1 < "$HERE/cp932-names.patch"

# Shift-JIS double-byte table used by the patch.
python3 - <<'EOF'
leads = list(range(0x81, 0xA0)) + list(range(0xE0, 0xFD))
trails = list(range(0x40, 0x7F)) + list(range(0x80, 0xFD))
with open('src/CPP/Common/Cp932Table.h', 'w') as f:
    f.write('/* CP932 double-byte decode table: rows = lead bytes 0x81-0x9F, 0xE0-0xFC;'
            ' columns = trail bytes 0x40-0x7E, 0x80-0xFC; 0 = invalid. */\n')
    f.write('static const unsigned short g_Cp932Table[%d][%d] = {\n' % (len(leads), len(trails)))
    for l in leads:
        row = []
        for t in trails:
            try:
                c = bytes([l, t]).decode('cp932')
                row.append(ord(c) if len(c) == 1 and ord(c) < 0x10000 else 0)
            except UnicodeDecodeError:
                row.append(0)
        f.write('{' + ','.join('0x%x' % v for v in row) + '},\n')
    f.write('};\n')
EOF

cd src/CPP/7zip/Bundles/Alone2
PATH="$WORK/bin:$PATH" make -j"$(nproc)" -f ../../cmpl_clang_arm64.mak \
    LIB2=-ldl "LDFLAGS_STATIC_3=-static-libstdc++ -s"
cp b/c_arm64/7zz "$OUT"
echo "installed $OUT"
