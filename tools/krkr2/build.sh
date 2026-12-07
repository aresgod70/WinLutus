#!/usr/bin/env bash
# Build native arm64-v8a libkrkr2.so (2468785842/krkr2 with statically linked
# SDL 3.4.8 shaded to org.libsdl3.app), shaded SDL3 Java glue, and English
# runtime assets for Winlator.
#
# Usage:
#   tools/krkr2/build.sh [work_dir] [--install]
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
WORK="${WORK:-$HOME/krkr2-build}"

UPSTREAM_REPO="https://github.com/2468785842/krkr2.git"
VCPKG_BASELINE="aa40adda5352e87655b8583cfb2451d5e9e276fd"
SDL3_RELEASE="release-3.4.8"
SDL3_SHA512="df5a323af7ac366661a3c0e887969c72584d232f3cc211419d59b0487b620b6b2859d4549c9e8df002ee489290062e466fcfddf7edc0872a37b1f2845e81c0f3"
ABI="arm64-v8a"
NPROC="$(nproc 2>/dev/null || echo 4)"

# Locate Android NDK r28
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    for cand in \
        "$WORK/tools/android-ndk-r28c" \
        "/opt/android-ndk-r28c" \
        "${ANDROID_HOME:-}/ndk/28.0.13004108" \
        "$HOME/Android/Sdk/ndk/28.0.13004108"; do
        if [[ -d "$cand" && -f "$cand/build/cmake/android.toolchain.cmake" ]]; then
            ANDROID_NDK_HOME="$cand"
            break
        fi
    done
fi
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK r28}"
export ANDROID_NDK_HOME

# Locate or bootstrap vcpkg
VCPKG_ROOT="${VCPKG_ROOT:-$WORK/vcpkg}"
if [[ ! -x "$VCPKG_ROOT/vcpkg" ]]; then
    echo "== Bootstrapping vcpkg ($VCPKG_BASELINE) in $VCPKG_ROOT"
    mkdir -p "$WORK"
    if [[ ! -d "$VCPKG_ROOT/.git" ]]; then
        git clone --filter=blob:none https://github.com/microsoft/vcpkg.git "$VCPKG_ROOT"
    fi
    git -C "$VCPKG_ROOT" checkout "$VCPKG_BASELINE"
    "$VCPKG_ROOT/bootstrap-vcpkg.sh" -disableMetrics
fi
export VCPKG_ROOT
export VCPKG_MAX_CONCURRENCY="${VCPKG_MAX_CONCURRENCY:-$NPROC}"

SRC_DIR="$WORK/krkr2"
echo "== [1/5] Preparing krkr2 source in $SRC_DIR"
mkdir -p "$WORK"
if [[ ! -d "$SRC_DIR/.git" ]]; then
    git clone --depth 1 "$UPSTREAM_REPO" "$SRC_DIR"
fi
git -C "$SRC_DIR" checkout -- vcpkg/ports/sdl3/portfile.cmake cpp/core/environ/Application.cpp cpp/core/tjs2/tjsInterCodeGen.cpp cpp/core/tjs2/tjsInterCodeGen.h cpp/core/environ/sdl3/android/NativeHost.cpp cpp/core/environ/sdl3/SdlHost.cpp cpp/core/visual/impl/WindowImpl.cpp cpp/core/storage/impl/FileMedia.cpp platforms/android/cpp/main.cpp cpp/core/utils/impl/ThreadImpl.cpp cpp/core/visual/RenderManager.cpp cpp/core/visual/LayerBitmapIntf.cpp cpp/core/imageops/ImageOps_native.cpp
rm -rf "$SRC_DIR/vcpkg/ports/libiconv"
cp -r "$VCPKG_ROOT/ports/libiconv" "$SRC_DIR/vcpkg/ports/libiconv"

echo "== [2/5] Applying Winlator Android patches (org.libsdl3.app shading + GNU libiconv + krkr2/ assets)"
python3 "$SCRIPT_DIR/patch_sources.py" "$SRC_DIR"

BUILD_DIR="$WORK/build-$ABI"
echo "== [3/5] Configuring & building libkrkr2.so ($ABI, static STL, SDL3 shaded)"
cmake -S "$SRC_DIR" -B "$BUILD_DIR" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DANDROID=ON \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM=android-28 \
    -DANDROID_STL=c++_static \
    -DENABLE_TESTS=OFF \
    -DBUILD_TOOLS=OFF \
    -DKRKR2_ENABLE_CIALLLANG=OFF \
    -DKRKR2_ENABLE_PSD=ON \
    -DVCPKG_INSTALL_OPTIONS=--clean-after-build

cmake --build "$BUILD_DIR" --target krkr2 --parallel "$NPROC"

echo "== [4/5] Preparing shaded SDL 3.4.8 Java sources (org.libsdl3.app)"
OUT_DIR="$WORK/out"
OUT_LIBS="$OUT_DIR/jniLibs/$ABI"
OUT_JAVA="$OUT_DIR/java/org/libsdl3/app"
OUT_ASSETS="$OUT_DIR/assets/krkr2"
rm -rf "$OUT_DIR"
mkdir -p "$OUT_LIBS" "$OUT_JAVA" "$OUT_ASSETS/locale"

SDL_TAR="$WORK/sdl-${SDL3_RELEASE}.tar.gz"
if [[ ! -f "$SDL_TAR" ]]; then
    curl -fL "https://codeload.github.com/libsdl-org/SDL/tar.gz/refs/tags/${SDL3_RELEASE}" -o "$SDL_TAR"
fi
ACTUAL_SHA="$(sha512sum "$SDL_TAR" | awk '{print $1}')"
if [[ "$ACTUAL_SHA" != "$SDL3_SHA512" ]]; then
    echo "ERROR: SHA-512 mismatch for $SDL_TAR" >&2
    exit 1
fi

SDL_STAGE="$WORK/sdl-java-stage"
rm -rf "$SDL_STAGE"
mkdir -p "$SDL_STAGE"
tar -xzf "$SDL_TAR" -C "$SDL_STAGE" "SDL-${SDL3_RELEASE}/android-project/app/src/main/java/org/libsdl/app"
cp "$SDL_STAGE/SDL-${SDL3_RELEASE}/android-project/app/src/main/java/org/libsdl/app/"*.java "$OUT_JAVA/"
cp "$SRC_DIR/platforms/android/app/src/main/java/org/libsdl/app/KrkrTextInput.java" "$OUT_JAVA/"

python3 - "$OUT_JAVA" <<'PY'
import pathlib, sys
root = pathlib.Path(sys.argv[1])
for jf in sorted(root.glob("*.java")):
    s = jf.read_text(encoding="utf-8")
    s = s.replace("org.libsdl.app", "org.libsdl3.app")
    if jf.name == "SDLInputConnection.java":
        old = "SDLInputConnection.nativeCommitText(pendingText, 0);"
        assert old in s, "SDLInputConnection patch anchor missing"
        s = s.replace(old, "KrkrTextInput.commit(pendingText);")
    elif jf.name == "SDLActivity.java":
        pairs = [
            ("if (isTextInputEvent(event)) {",
             "if (isTextInputEvent(event) && Character.isValidCodePoint(event.getUnicodeChar())) {"),
            ("ic.commitText(String.valueOf((char) event.getUnicodeChar()), 1);",
             "ic.commitText(new String(Character.toChars(event.getUnicodeChar())), 1);"),
            ("SDLInputConnection.nativeCommitText(String.valueOf((char) event.getUnicodeChar()), 1);",
             "KrkrTextInput.commit(new String(Character.toChars(event.getUnicodeChar())));"),
        ]
        for old, new in pairs:
            assert old in s, f"SDLActivity anchor missing: {old}"
            s = s.replace(old, new)
    elif jf.name == "SDLControllerManager.java":
        for sig in [
            "static native void nativeAddJoystick(",
            "static native void nativeRemoveJoystick(",
            "static native void onNativeJoy(",
            "static native void onNativeHat(",
        ]:
            s = s.replace(sig, "public " + sig)
    jf.write_text(s, encoding="utf-8")
print(f"Shaded {len(list(root.glob('*.java')))} SDL3 Java files into org.libsdl3.app")
PY
rm -rf "$SDL_STAGE"

echo "== [5/5] Stripping & verifying libkrkr2.so + packaging English assets"
BUILT_SO="$(find "$BUILD_DIR" -maxdepth 4 -name 'libkrkr2.so' | head -n 1)"
if [[ -z "$BUILT_SO" || ! -f "$BUILT_SO" ]]; then
    echo "ERROR: libkrkr2.so not found under $BUILD_DIR" >&2
    exit 1
fi
cp "$BUILT_SO" "$OUT_LIBS/libkrkr2.so"

LLVM_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
"$LLVM_BIN/llvm-strip" --strip-unneeded "$OUT_LIBS/libkrkr2.so"

echo "  Size: $(ls -lh "$OUT_LIBS/libkrkr2.so" | awk '{print $5}')"
echo "  SONAME / NEEDED:"
"$LLVM_BIN/llvm-readelf" -d "$OUT_LIBS/libkrkr2.so" | grep -E 'SONAME|NEEDED' || true
echo "  LOAD align:"
"$LLVM_BIN/llvm-readelf" -l "$OUT_LIBS/libkrkr2.so" | awk '/LOAD/{print "   ", $NF}' | sort -u

# Verify zero unshaded org_libsdl_app JNI symbols or org/libsdl/app strings remain
# (capture output first to avoid SIGPIPE with `set -o pipefail` + `grep -q`)
NM_OUT="$("$LLVM_BIN/llvm-nm" -D "$OUT_LIBS/libkrkr2.so")"
STR_OUT="$(strings "$OUT_LIBS/libkrkr2.so")"
if grep -q "Java_org_libsdl_app_" <<<"$NM_OUT"; then
    echo "ERROR: Found unshaded Java_org_libsdl_app_ symbols in libkrkr2.so!" >&2
    exit 1
fi
if grep -qE "org[/.]libsdl[/.]app" <<<"$STR_OUT"; then
    echo "ERROR: Found unshaded org/libsdl/app strings in libkrkr2.so!" >&2
    exit 1
fi
if ! grep -q "Java_org_libsdl3_app_SDLActivity_nativeRunMain" <<<"$NM_OUT"; then
    echo "ERROR: Missing shaded Java_org_libsdl3_app_SDLActivity_nativeRunMain symbol in libkrkr2.so!" >&2
    exit 1
fi
if ! grep -q "Java_org_libsdl3_app_KrkrTextInput_commit" <<<"$NM_OUT"; then
    echo "ERROR: Missing Java_org_libsdl3_app_KrkrTextInput_commit symbol in libkrkr2.so!" >&2
    exit 1
fi
if ! grep -q "Java_com_winlator_krkr2_KrkrGameActivity_requestGameClose" <<<"$NM_OUT"; then
    echo "ERROR: Missing KrkrGameActivity_requestGameClose symbol!" >&2
    exit 1
fi
if ! grep -q " T libiconv_open" <<<"$NM_OUT"; then
    echo "ERROR: libkrkr2.so is missing GNU libiconv_open!" >&2
    exit 1
fi
if ! grep -qx "CP932" <<<"$STR_OUT"; then
    echo "ERROR: Missing CP932 charset table from GNU libiconv in libkrkr2.so!" >&2
    exit 1
fi

cp "$SRC_DIR/assets/locale/en_us.json" "$OUT_ASSETS/locale/en_us.json"
cp "$SRC_DIR/assets/default.cur" "$OUT_ASSETS/default.cur"

if [[ "$DO_INSTALL" -eq 1 ]]; then
    echo "== Installing outputs into $REPO_ROOT"
    mkdir -p "$REPO_ROOT/app/src/main/jniLibs/$ABI" \
             "$REPO_ROOT/app/src/main/java/org/libsdl3/app" \
             "$REPO_ROOT/app/src/main/assets/krkr2/locale"
    cp "$OUT_LIBS/libkrkr2.so" "$REPO_ROOT/app/src/main/jniLibs/$ABI/libkrkr2.so"
    rm -f "$REPO_ROOT/app/src/main/java/org/libsdl3/app/"*.java
    cp "$OUT_JAVA/"*.java "$REPO_ROOT/app/src/main/java/org/libsdl3/app/"
    if [[ ! -f "$REPO_ROOT/app/src/main/assets/krkr2/locale/en_us.json" ]]; then
        cp "$OUT_ASSETS/locale/en_us.json" "$REPO_ROOT/app/src/main/assets/krkr2/locale/en_us.json"
    fi
    cp "$OUT_ASSETS/default.cur" "$REPO_ROOT/app/src/main/assets/krkr2/default.cur"
    echo "Installed libkrkr2.so, org.libsdl3.app Java glue, and krkr2 assets!"
else
    echo "Built outputs in $OUT_DIR (re-run with --install to copy into app/src/main/)"
fi
