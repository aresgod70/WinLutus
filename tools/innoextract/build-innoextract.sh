#!/bin/sh
# Builds innoextract (Inno Setup installer unpacker) for Android arm64 and installs it as
# app/src/main/jniLibs/arm64-v8a/libinnoextract.so. The Files tab runs it from the app's
# native library dir, like lib7zz.so.
#
# Sources: innoextract (zlib license, see LICENSE.txt) at a fixed upstream commit, plus
# inno-6.7.patch (Inno Setup 6.4.2 to 6.7 setup data, Shift-JIS names without iconv).
# Linked statically against Boost (Boost license, with zlib and bzip2 sources) and
# liblzma from xz (0BSD).
#
# Needs a Linux NDK (cmake toolchain) and a host C++ compiler for Boost's b2:
#   NDK=/path/to/android-ndk-r28c tools/innoextract/build-innoextract.sh
# Set CACHE to a folder holding already downloaded archives to skip the downloads.
set -e

INNOEXTRACT_COMMIT=6e9e34ed0876014fdb46e684103ef8c3605e382e
BOOST_VERSION=1.86.0
XZ_VERSION=5.6.4
ZLIB_VERSION=1.3.1
BZIP2_VERSION=1.0.8
API=26

HERE=$(cd "$(dirname "$0")" && pwd)
OUT="$HERE/../../app/src/main/jniLibs/arm64-v8a/libinnoextract.so"
WORK=${WORK:-$(mktemp -d)}
CACHE=${CACHE:-$WORK}
: "${NDK:?set NDK to a Linux Android NDK folder}"

TOOLS="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -x "$TOOLS/clang" ] || { echo "no Linux clang in $NDK" >&2; exit 1; }
JOBS=$(nproc)
PREFIX="$WORK/prefix"
CMAKE_ANDROID="-DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-$API -DCMAKE_BUILD_TYPE=Release"

fetch() { # url file
    [ -f "$CACHE/$2" ] || curl -fsSL -o "$CACHE/$2" "$1"
}

mkdir -p "$WORK/src" "$PREFIX"
cd "$WORK"
B=$(echo "$BOOST_VERSION" | tr . _)
fetch "https://archives.boost.io/release/$BOOST_VERSION/source/boost_$B.tar.bz2" boost.tar.bz2
fetch "https://github.com/tukaani-project/xz/releases/download/v$XZ_VERSION/xz-$XZ_VERSION.tar.gz" xz.tar.gz
fetch "https://zlib.net/fossils/zlib-$ZLIB_VERSION.tar.gz" zlib.tar.gz
fetch "https://sourceware.org/pub/bzip2/bzip2-$BZIP2_VERSION.tar.gz" bzip2.tar.gz
fetch "https://github.com/dscharrer/innoextract/archive/$INNOEXTRACT_COMMIT.tar.gz" innoextract.tar.gz
for a in boost.tar.bz2 xz.tar.gz zlib.tar.gz bzip2.tar.gz innoextract.tar.gz; do
    tar -xf "$CACHE/$a" -C src
done

# liblzma
cmake -S "src/xz-$XZ_VERSION" -B build-xz $CMAKE_ANDROID -DCMAKE_INSTALL_PREFIX="$PREFIX" \
    -DBUILD_SHARED_LIBS=OFF -DXZ_TOOL_XZ=OFF -DXZ_TOOL_XZDEC=OFF -DXZ_TOOL_LZMADEC=OFF \
    -DXZ_TOOL_LZMAINFO=OFF -DXZ_TOOL_SCRIPTS=OFF -DXZ_DOC=OFF -DXZ_NLS=OFF -DXZ_ENCODERS= \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON
cmake --build build-xz -j"$JOBS"
cmake --install build-xz

# Boost (zlib and bzip2 compiled into boost_iostreams' companion libraries)
cd "src/boost_$B"
./bootstrap.sh --with-libraries=iostreams,filesystem,date_time,system,program_options
cat > user-config.jam <<EOF
using clang : android : $TOOLS/clang++ --target=aarch64-linux-android$API :
    <archiver>$TOOLS/llvm-ar <ranlib>$TOOLS/llvm-ranlib ;
EOF
./b2 -j"$JOBS" --user-config=user-config.jam toolset=clang-android target-os=android \
    architecture=arm address-model=64 link=static variant=release threading=multi \
    cxxflags=-fPIC "cflags=-fPIC -DHAVE_UNISTD_H" \
    -sZLIB_SOURCE="$WORK/src/zlib-$ZLIB_VERSION" -sBZIP2_SOURCE="$WORK/src/bzip2-$BZIP2_VERSION" \
    -sNO_LZMA=1 -sNO_ZSTD=1 --prefix="$PREFIX" install
cd "$WORK"

# innoextract
SRC="src/innoextract-$INNOEXTRACT_COMMIT"
patch -d "$SRC" -p1 < "$HERE/inno-6.7.patch"
cmake -S "$SRC" -B build-ie $CMAKE_ANDROID -DUSE_STATIC_LIBS=ON -DWITH_CONV=builtin \
    -DBoost_ROOT="$PREFIX" -DBoost_NO_SYSTEM_PATHS=ON -DBoost_USE_STATIC_LIBS=ON \
    -DCMAKE_FIND_ROOT_PATH="$PREFIX" \
    -DLZMA_INCLUDE_DIR="$PREFIX/include" -DLZMA_LIBRARY="$PREFIX/lib/liblzma.a" \
    -DZLIB_INCLUDE_DIR="$WORK/src/zlib-$ZLIB_VERSION" -DZLIB_LIBRARY="$PREFIX/lib/libboost_zlib.a" \
    -DBZIP2_INCLUDE_DIR="$WORK/src/bzip2-$BZIP2_VERSION" \
    -DBZIP2_LIBRARY_RELEASE="$PREFIX/lib/libboost_bzip2.a" \
    -DCMAKE_EXE_LINKER_FLAGS="-static-libstdc++"
cmake --build build-ie -j"$JOBS" --target innoextract
"$TOOLS/llvm-strip" -o "$OUT" build-ie/innoextract
echo "installed $OUT"
