#!/usr/bin/env bash
# Build native arm64-v8a mkxp-z libraries and Ruby 3.1 stdlib archive for Winlator.
#
# Based on BookerRues9/mkxp-z-android-reworked (GPLv2+ / mkxp-z).
# Produces:
#   - app/src/main/jniLibs/arm64-v8a/{libSDL2,libSDL2_image,libSDL2_ttf,libSDL2_sound,libopenal,libruby,libmkxp-z}.so
#   - app/src/main/assets/mkxp_ruby.tzst (Ruby 3.1 stdlib .rb files)
#
# Requirements on Linux / WSL2:
#   - Android NDK r25c (25.2.9519653), e.g. /opt/android-ndk-r25c or $ANDROID_HOME/ndk/25.2.9519653
#   - Standard build tools: gcc, g++, make, cmake, autoconf, automake, libtool, pkg-config,
#     bison, xxd, perl, git, curl, wget, python3, zstd, ta
#   - Host Ruby 3.1.x (built automatically into $WORK/host-ruby-3.1 if system ruby is not 3.1.x)
#
# Usage:
#   tools/mkxp-z/build.sh [work_dir] [--install]
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

WORK=""
DO_INSTALL=0
for arg in "$@"; do
    case "$arg" in
        --install) DO_INSTALL=1 ;;
        *) WORK="$arg" ;;
    esac
done
WORK="${WORK:-$HOME/mkxp-z-build}"

UPSTREAM_REPO="https://github.com/BookerRues9/mkxp-z-android-reworked.git"
UPSTREAM_REF="${UPSTREAM_REF:-a36f0d6d77dc84bd531f5c4ce2a88a15337e1e3f}"
HOST_RUBY_VERSION="${HOST_RUBY_VERSION:-3.1.6}"
ABI="arm64-v8a"
NPROC="$(nproc 2>/dev/null || echo 4)"

# Locate Android NDK r25c
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    for cand in \
        "/opt/android-ndk-r25c" \
        "${ANDROID_HOME:-}/ndk/25.2.9519653" \
        "$HOME/Android/Sdk/ndk/25.2.9519653"; do
        if [[ -d "$cand" && -x "$cand/ndk-build" ]]; then
            ANDROID_NDK_HOME="$cand"
            break
        fi
    done
fi
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK r25c (25.2.9519653)}"
export ANDROID_NDK_HOME

case "$(uname -s)" in
    Darwin) export ARCH=darwin-x86_64 ;;
    *)      export ARCH=linux-x86_64 ;;
esac

mkdir -p "$WORK"
SRC_DIR="$WORK/mkxp-z-android-reworked"

echo "== [1/6] Ensuring host Ruby 3.1.x (matches mkxp-z-3.1.7 target)"
HOST_RUBY_PREFIX="$WORK/host-ruby-${HOST_RUBY_VERSION}"
if command -v ruby >/dev/null 2>&1 && ruby -e 'exit(RUBY_VERSION.start_with?("3.1.") ? 0 : 1)'; then
    echo "Using system $(ruby --version)"
else
    if [[ ! -x "$HOST_RUBY_PREFIX/bin/ruby" ]]; then
        echo "Building host Ruby ${HOST_RUBY_VERSION} in $HOST_RUBY_PREFIX ..."
        RUBY_TAR="ruby-${HOST_RUBY_VERSION}.tar.xz"
        RUBY_URL="https://cache.ruby-lang.org/pub/ruby/3.1/${RUBY_TAR}"
        mkdir -p "$WORK/tmp-host-ruby"
        (
            cd "$WORK/tmp-host-ruby"
            if [[ ! -f "$RUBY_TAR" ]]; then
                curl -fL "$RUBY_URL" -o "$RUBY_TAR"
            fi
            rm -rf "ruby-${HOST_RUBY_VERSION}"
            tar -xf "$RUBY_TAR"
            cd "ruby-${HOST_RUBY_VERSION}"
            ./configure --prefix="$HOST_RUBY_PREFIX" --disable-install-doc --disable-install-rdoc --without-gmp
            make -j"$NPROC"
            make install
        )
        rm -rf "$WORK/tmp-host-ruby"
    fi
    export PATH="$HOST_RUBY_PREFIX/bin:$PATH"
    echo "Using host $(ruby --version)"
fi

export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$ARCH/bin:$PATH"

echo "== [2/6] Fetching mkxp-z-android-reworked ($UPSTREAM_REF)"
if [[ ! -d "$SRC_DIR/.git" ]]; then
    git clone "$UPSTREAM_REPO" "$SRC_DIR"
fi
(
    cd "$SRC_DIR"
    git fetch -q origin "$UPSTREAM_REF" || true
    git checkout -q "$UPSTREAM_REF"
    # Reset tracked mkxp-z sources cleanly before applying Winlator patch
    git checkout -q -- app/jni/mkxp-z
)

echo "== [3/6] Fetching native dependencies & applying Winlator patches"
(
    cd "$SRC_DIR/app/jni"
    bash get_deps.sh
)
(
    cd "$SRC_DIR/app/jni/mkxp-z"
    patch -p1 --forward < "$SCRIPT_DIR/patches/winlator-android.patch"
    # native blend/invert for scripts that use tktk_bitmap.dll (see compat.rb)
    rm -f shader/wlBlend.frag
    patch -p1 --forward < "$SCRIPT_DIR/patches/tktk-bitmap.patch"
    # Stretch Screen and Pause from the game menu
    patch -p1 --forward < "$SCRIPT_DIR/patches/menu-switches.patch"
    # text drawing without GPU stalls on phones
    patch -p1 --forward < "$SCRIPT_DIR/patches/text-upload.patch"
    # outlined text from its own font handle, so glyphs stay cached
    patch -p1 --forward < "$SCRIPT_DIR/patches/font-outline.patch"
    # don't crash on a Game.ini title in an encoding iconv can't open
    patch -p1 --forward < "$SCRIPT_DIR/patches/encoding-fallback.patch"
    # dispose / disposed? on a sprite whose initialize skipped super
    patch -p1 --forward < "$SCRIPT_DIR/patches/disposable-no-super.patch"
    # Rijndael-CBC for games that encrypt data/saves through wfcrypt.dll
    rm -f binding/wl-rijndael.h
    patch -p1 --forward < "$SCRIPT_DIR/patches/wfcrypt-rijndael.patch"
    # log how long the startup file walk takes and when game scripts start
    patch -p1 --forward < "$SCRIPT_DIR/patches/startup-log.patch"
    # Bitmap#draw_text returns nil like RGSS (menus that insert the result as text)
    patch -p1 --forward < "$SCRIPT_DIR/patches/draw-text-nil.patch"
    # path cache: entry types from readdir instead of one stat per file
    patch -p1 --forward < "$SCRIPT_DIR/patches/path-cache-readdir.patch"
    # path cache: entry types of zipped games and RTP folders without a stat each
    patch -p1 --forward < "$SCRIPT_DIR/patches/path-cache-zip.patch"
    # zip lookups for compat.rb, so File/Dir calls also find files in a zipped game
    patch -p1 --forward < "$SCRIPT_DIR/patches/zip-file-access.patch"
    # re-root the game's zip when a launcher changes into a bundled game
    patch -p1 --forward < "$SCRIPT_DIR/patches/zip-chdir.patch"
    # Marshal.load: leave strings that are not valid UTF-8 binary
    patch -p1 --forward < "$SCRIPT_DIR/patches/marshal-binary-strings.patch"
    # Table#[]= outside the table is ignored even when the value is nil
    patch -p1 --forward < "$SCRIPT_DIR/patches/table-oob-write.patch"
    # fonts are found by every family name in them, as on Windows
    patch -p1 --forward < "$SCRIPT_DIR/patches/font-family-names.patch"
    # files are opened whatever their case, as on Windows (zipped games)
    patch -p1 --forward < "$SCRIPT_DIR/patches/case-fallback.patch"
    # a finger on the game picture is the mouse (mouse-only games)
    patch -p1 --forward < "$SCRIPT_DIR/patches/touch-mouse.patch"
    # bool properties take any value, as in RGSS (visible = 1)
    patch -p1 --forward < "$SCRIPT_DIR/patches/bool-truthy.patch"
    # top-level self is main, as in RGSS (include Module at the top of a script)
    patch -p1 --forward < "$SCRIPT_DIR/patches/toplevel-self.patch"
    sh make_xxd.sh
)
(
    # zip names from the Info-ZIP Unicode Path field (zips made by some Windows tools)
    cd "$SRC_DIR/app/jni/physfs"
    git checkout -q -- src/physfs_archiver_zip.c
    patch -p1 --forward < "$SCRIPT_DIR/patches/physfs-unicode-path.patch"
    # decompress smaller zip entries once, so seeking in them is cheap
    patch -p1 --forward < "$SCRIPT_DIR/patches/physfs-zip-memory.patch"
)

echo "== [4/6] Building prebuilt native dependencies for $ABI (pixman, iconv, openal, openssl, ruby)"
(
    cd "$SRC_DIR/app/jni"
    make ABI="$ABI"
)

echo "== [5/6] Building mkxp-z + SDL2 shared libraries via ndk-build for $ABI"
(
    cd "$SRC_DIR/app/jni"
    "$ANDROID_NDK_HOME/ndk-build" \
        NDK_PROJECT_PATH="$SRC_DIR/app" \
        APP_BUILD_SCRIPT="$SRC_DIR/app/jni/Android.mk" \
        NDK_APPLICATION_MK="$SRC_DIR/app/jni/Application.mk" \
        APP_ABI="$ABI" \
        -j"$NPROC"
)

echo "== [6/6] Packaging outputs & verifying ELF alignment"
OUT_DIR="$WORK/out"
OUT_LIBS="$OUT_DIR/jniLibs/$ABI"
rm -rf "$OUT_DIR"
mkdir -p "$OUT_LIBS" "$OUT_DIR/assets"

EXPECTED_LIBS=(
    libSDL2.so
    libSDL2_image.so
    libSDL2_ttf.so
    libSDL2_sound.so
    libopenal.so
    libruby.so
    libmkxp-z.so
)

READELF="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$ARCH/bin/llvm-readelf"
for lib in "${EXPECTED_LIBS[@]}"; do
    src_lib="$SRC_DIR/app/libs/$ABI/$lib"
    if [[ ! -f "$src_lib" ]]; then
        echo "ERROR: Missing expected built library: $src_lib" >&2
        exit 1
    fi
    cp "$src_lib" "$OUT_LIBS/$lib"
    soname="$("$READELF" -d "$OUT_LIBS/$lib" | grep SONAME || true)"
    align="$("$READELF" -l "$OUT_LIBS/$lib" | awk '/LOAD/{print $NF}' | sort -u | tr '\n' ' ')"
    printf "  %-20s %-35s LOAD align: %s\n" "$lib" "$soname" "$align"
done

# Package Ruby 3.1 stdlib (.rb files) into mkxp_ruby.tzst
RUBY_STDLIB_DIR="$SRC_DIR/app/jni/build-$ABI/lib/ruby/3.1.0"
if [[ ! -d "$RUBY_STDLIB_DIR" ]]; then
    echo "ERROR: Missing Ruby stdlib directory: $RUBY_STDLIB_DIR" >&2
    exit 1
fi
STAGE_RUBY="$OUT_DIR/ruby_stage"
mkdir -p "$STAGE_RUBY"
cp -a "$RUBY_STDLIB_DIR" "$STAGE_RUBY/3.1.0"
# Remove test/rdoc/bundler/rubygems bloat not needed by RGSS games (keep full core stdlib)
rm -rf "$STAGE_RUBY/3.1.0/rdoc" "$STAGE_RUBY/3.1.0/bundler" "$STAGE_RUBY/3.1.0/irb" \
       "$STAGE_RUBY/3.1.0/rubygems" "$STAGE_RUBY/3.1.0/rubygems.rb" "$STAGE_RUBY/3.1.0/rinda" \
       "$STAGE_RUBY/3.1.0/drb" "$STAGE_RUBY/3.1.0/rss" "$STAGE_RUBY/3.1.0/webrick"
(cd "$STAGE_RUBY" && tar --owner=0 --group=0 --numeric-owner -cf - 3.1.0) | zstd -19 -q -o "$OUT_DIR/assets/mkxp_ruby.tzst"
rm -rf "$STAGE_RUBY"

ls -lh "$OUT_LIBS" "$OUT_DIR/assets/mkxp_ruby.tzst"

if [[ "$DO_INSTALL" -eq 1 ]]; then
    echo "== Installing artifacts into $REPO_ROOT"
    mkdir -p "$REPO_ROOT/app/src/main/jniLibs/$ABI" "$REPO_ROOT/app/src/main/assets"
    cp "$OUT_LIBS"/*.so "$REPO_ROOT/app/src/main/jniLibs/$ABI/"
    cp "$OUT_DIR/assets/mkxp_ruby.tzst" "$REPO_ROOT/app/src/main/assets/"
    echo "Installed .so libraries and mkxp_ruby.tzst into repo!"
else
    echo "Built outputs in $OUT_DIR (re-run with --install to copy into app/src/main/)"
fi
