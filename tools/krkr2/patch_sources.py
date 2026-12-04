#!/usr/bin/env python3
"""
Apply Winlator Android integration patches to a clean 2468785842/krkr2 checkout:
  1. Shade SDL 3.4.8 JNI/Java references from org.libsdl.app -> org.libsdl3.app
     inside vcpkg's sdl3 overlay port so it coexists with mkxp-z's SDL2 glue.
  2. Rename NativeHost.cpp JNI exports to org.libsdl3.app.KrkrTextInput and
     com.winlator.krkr2.KrkrGameActivity.
  3. Namespace APK assets under assets/krkr2/ and fall back to Android system
     CJK fonts for NotoSansCJK-Regular.ttc (saving ~19 MB of APK bloat).
"""
import pathlib
import sys


def patch_sdl3_portfile(root: pathlib.Path) -> None:
    portfile = root / "vcpkg" / "ports" / "sdl3" / "portfile.cmake"
    text = portfile.read_text(encoding="utf-8")
    marker = "# Winlator: shade org.libsdl.app -> org.libsdl3.app"
    if marker in text:
        return

    anchor = 'string(COMPARE EQUAL "${VCPKG_LIBRARY_LINKAGE}" "static" SDL_STATIC)'
    if anchor not in text:
        raise RuntimeError(f"Anchor not found in {portfile}")

    snippet = f"""{marker}
file(GLOB_RECURSE WINLATOR_SDL3_ANDROID_SRCS
    "${{SOURCE_PATH}}/src/core/android/*.c"
    "${{SOURCE_PATH}}/src/core/android/*.h"
    "${{SOURCE_PATH}}/src/hidapi/android/*.cpp"
    "${{SOURCE_PATH}}/src/hidapi/android/*.h"
    "${{SOURCE_PATH}}/src/audio/android/*.c"
    "${{SOURCE_PATH}}/src/video/android/*.c"
    "${{SOURCE_PATH}}/src/joystick/android/*.c"
    "${{SOURCE_PATH}}/src/sensor/android/*.c"
    "${{SOURCE_PATH}}/src/camera/android/*.c"
    "${{SOURCE_PATH}}/src/dialog/android/*.c"
    "${{SOURCE_PATH}}/src/filesystem/android/*.c"
    "${{SOURCE_PATH}}/src/locale/android/*.c"
    "${{SOURCE_PATH}}/src/misc/android/*.c"
    "${{SOURCE_PATH}}/src/power/android/*.c"
    "${{SOURCE_PATH}}/src/storage/generic/*.c"
)
foreach(_sdl_src IN LISTS WINLATOR_SDL3_ANDROID_SRCS)
    file(READ "${{_sdl_src}}" _sdl_content)
    string(REPLACE "org/libsdl/app" "org/libsdl3/app" _sdl_content "${{_sdl_content}}")
    string(REPLACE "org.libsdl.app" "org.libsdl3.app" _sdl_content "${{_sdl_content}}")
    string(REPLACE "org_libsdl_app" "org_libsdl3_app" _sdl_content "${{_sdl_content}}")
    file(WRITE "${{_sdl_src}}" "${{_sdl_content}}")
endforeach()

{anchor}"""
    portfile.write_text(text.replace(anchor, snippet, 1), encoding="utf-8")
    print(f"Patched {portfile}")


def patch_libiconv_port(root: pathlib.Path) -> None:
    port_dir = root / "vcpkg" / "ports" / "libiconv"
    portfile = port_dir / "portfile.cmake"
    if not portfile.is_file():
        raise RuntimeError(f"Expected overlay copy at {portfile}")

    text = portfile.read_text(encoding="utf-8")
    marker = "# Winlator: always build GNU libiconv on Android (Bionic API 28+ iconv lacks CP932/Shift-JIS)"
    if marker not in text:
        old = 'if(VCPKG_DETECTED_CMAKE_SYSTEM_VERSION VERSION_LESS "28")'
        if old not in text:
            raise RuntimeError(f"Expected Android API 28 guard in {portfile}")
        text = text.replace(
            old,
            f"{marker}\n        if(TRUE)",
            1,
        )
        portfile.write_text(text, encoding="utf-8")
        print(f"Patched {portfile}")

    wrapper = port_dir / "vcpkg-cmake-wrapper.cmake"
    wtext = wrapper.read_text(encoding="utf-8")
    wmarker = "# Winlator: prefer GNU libiconv over Bionic UTF-only stub on Android"
    if wmarker not in wtext:
        anchor = "_find_package(${ARGS})"
        if anchor not in wtext:
            raise RuntimeError(f"Expected {anchor} in {wrapper}")
        snippet = f"""{wmarker}
if(ANDROID AND EXISTS "${{_VCPKG_INSTALLED_DIR}}/${{VCPKG_TARGET_TRIPLET}}/include/iconv.h")
    set(Iconv_IS_BUILT_IN FALSE CACHE BOOL "Use GNU libiconv on Android" FORCE)
    set(Iconv_INCLUDE_DIR "${{_VCPKG_INSTALLED_DIR}}/${{VCPKG_TARGET_TRIPLET}}/include" CACHE PATH "GNU libiconv include directory" FORCE)
    find_library(Iconv_LIBRARY NAMES iconv libiconv NAMES_PER_DIR PATHS "${{_VCPKG_INSTALLED_DIR}}/${{VCPKG_TARGET_TRIPLET}}/lib" NO_DEFAULT_PATH)
endif()

{anchor}"""
        wrapper.write_text(wtext.replace(anchor, snippet, 1), encoding="utf-8")
        print(f"Patched {wrapper}")


def patch_native_host(root: pathlib.Path) -> None:
    path = root / "cpp" / "core" / "environ" / "sdl3" / "android" / "NativeHost.cpp"
    text = path.read_text(encoding="utf-8")
    replacements = [
        (
            "Java_org_github_krkr2_GameActivity_requestGameClose",
            "Java_com_winlator_krkr2_KrkrGameActivity_requestGameClose",
        ),
        (
            "Java_org_libsdl_app_KrkrTextInput_commit",
            "Java_org_libsdl3_app_KrkrTextInput_commit",
        ),
    ]
    for old, new in replacements:
        if new in text:
            continue
        if old not in text:
            raise RuntimeError(f"Expected symbol {old} in {path}")
        text = text.replace(old, new)
    path.write_text(text, encoding="utf-8")
    print(f"Patched {path}")


def patch_android_main(root: pathlib.Path) -> None:
    path = root / "platforms" / "android" / "cpp" / "main.cpp"
    text = path.read_text(encoding="utf-8")
    if '"krkr2/" + name' in text:
        return

    old_open = """        Asset Open(const std::string &name) const {
            return { AAssetManager_open(assets, name.c_str(),
                                        AASSET_MODE_BUFFER),
                     AAsset_close };
        }

    public:
        explicit ApkAssets(AAssetManager *assets) : assets(assets) {}

        bool Exists(const std::string &name) const override {
            return std::filesystem::u8path(name).is_absolute()
                ? local.Exists(name)
                : bool(Open(name));
        }

        bool Read(const std::string &name,
                  const krkr::assets::Reader &reader) const override {
            if(std::filesystem::u8path(name).is_absolute())
                return local.Read(name, reader);
            auto asset = Open(name);
            if(!asset)
                return false;
            const auto size = AAsset_getLength64(asset.get());
            const auto *bytes = static_cast<const unsigned char *>(
                AAsset_getBuffer(asset.get()));
            if(size < 0 || (!bytes && size))
                return false;
            reader(bytes, static_cast<std::size_t>(size));
            return true;
        }"""

    new_open = """        Asset Open(const std::string &name) const {
            const std::string prefixed = "krkr2/" + name;
            if(auto *a = AAssetManager_open(assets, prefixed.c_str(),
                                            AASSET_MODE_BUFFER)) {
                return { a, AAsset_close };
            }
            return { AAssetManager_open(assets, name.c_str(),
                                        AASSET_MODE_BUFFER),
                     AAsset_close };
        }

        std::string FallbackSystemFont(const std::string &name) const {
            if(name != "NotoSansCJK-Regular.ttc")
                return {};
            static constexpr const char *kCandidates[] = {
                "/system/fonts/NotoSansCJK-Regular.ttc",
                "/product/fonts/NotoSansCJK-Regular.ttc",
                "/system_ext/fonts/NotoSansCJK-Regular.ttc",
                "/system/fonts/NotoSansJP-Regular.otf",
                "/system/fonts/NotoSansSC-Regular.otf",
                "/system/fonts/DroidSansFallback.ttf",
                "/system/fonts/Roboto-Regular.ttf",
            };
            for(const char *p : kCandidates) {
                if(local.Exists(p))
                    return p;
            }
            return {};
        }

    public:
        explicit ApkAssets(AAssetManager *assets) : assets(assets) {}

        bool Exists(const std::string &name) const override {
            if(std::filesystem::u8path(name).is_absolute())
                return local.Exists(name);
            if(Open(name))
                return true;
            return !FallbackSystemFont(name).empty();
        }

        bool Read(const std::string &name,
                  const krkr::assets::Reader &reader) const override {
            if(std::filesystem::u8path(name).is_absolute())
                return local.Read(name, reader);
            auto asset = Open(name);
            if(!asset) {
                const auto fallback = FallbackSystemFont(name);
                return !fallback.empty() && local.Read(fallback, reader);
            }
            const auto size = AAsset_getLength64(asset.get());
            const auto *bytes = static_cast<const unsigned char *>(
                AAsset_getBuffer(asset.get()));
            if(size < 0 || (!bytes && size))
                return false;
            reader(bytes, static_cast<std::size_t>(size));
            return true;
        }"""

    if old_open not in text:
        raise RuntimeError(f"Expected ApkAssets block not found in {path}")
    text = text.replace(old_open, new_open, 1)

    old_launch = """        const auto result =
            krkr::launch::PrepareDesktopLaunch(argc, argv.data());"""
    new_launch = """        extern void TVPRegisterAndroidPathPrefix(const std::string &path);
        TVPRegisterAndroidPathPrefix(files);
        for(size_t i = 1; i < arguments.size(); ++i) {
            const auto &a = arguments[i];
            if((a == "--game" || a == "--xp3") && i + 1 < arguments.size()) {
                TVPRegisterAndroidPathPrefix(arguments[i + 1]);
            } else if(a.rfind("default_font=", 0) == 0) {
                TVPRegisterAndroidPathPrefix(a.substr(13));
            } else if(!a.empty() && a[0] == '/') {
                TVPRegisterAndroidPathPrefix(a);
            }
        }
        const auto result =
            krkr::launch::PrepareDesktopLaunch(argc, argv.data());"""
    if old_launch not in text:
        raise RuntimeError(f"Expected PrepareDesktopLaunch block not found in {path}")
    text = text.replace(old_launch, new_launch, 1)
    path.write_text(text, encoding="utf-8")
    print(f"Patched {path}")


def patch_android_case_paths(root: pathlib.Path) -> None:
    fm = root / "cpp" / "core" / "storage" / "impl" / "FileMedia.cpp"
    text = fm.read_text(encoding="utf-8")
    if "TVPRegisterAndroidPathPrefix" in text:
        return

    old_inc = """#include <dirent.h>
#include <functional>
#include <sys/stat.h>"""
    new_inc = """#include <algorithm>
#include <dirent.h>
#include <functional>
#include <mutex>
#include <sys/stat.h>
#include <vector>"""
    if old_inc not in text:
        raise RuntimeError(f"Expected includes block in {fm}")
    text = text.replace(old_inc, new_inc, 1)

    old_ios = "#if defined(TVP_PLATFORM_IOS)"
    android_helper = """#if defined(__ANDROID__)
namespace {
    std::mutex g_androidPrefixMutex;
    std::vector<std::string> g_androidCasePrefixes;
}

void TVPRegisterAndroidPathPrefix(const std::string &rawPath) {
    if(rawPath.empty() || rawPath[0] != '/')
        return;
    std::lock_guard<std::mutex> lock(g_androidPrefixMutex);
    std::string cur = rawPath;
    while(cur.size() > 1 && cur.back() == '/')
        cur.pop_back();
    while(cur.size() > 1) {
        if(std::find(g_androidCasePrefixes.begin(), g_androidCasePrefixes.end(),
                     cur) == g_androidCasePrefixes.end()) {
            g_androidCasePrefixes.push_back(cur);
        }
        auto slash = cur.rfind('/');
        if(slash == std::string::npos || slash == 0)
            break;
        cur.resize(slash);
    }
    std::sort(g_androidCasePrefixes.begin(), g_androidCasePrefixes.end(),
              [](const std::string &a, const std::string &b) {
                  return a.size() > b.size();
              });
}
#endif

#if defined(TVP_PLATFORM_IOS)"""
    if old_ios not in text:
        raise RuntimeError(f"Expected iOS prefix block in {fm}")
    text = text.replace(old_ios, android_helper, 1)

    old_loop = """    while(*ptr) {
        const tjs_char *ptr_end = ptr;
        while(*ptr_end && *ptr_end != TJS_W('/'))
            ++ptr_end;
        if(ptr_end == ptr)
            break;
        const tjs_char *ptr_cur = ptr;
        tTJSNarrowStringHolder walker(ttstr(ptr, ptr_end - ptr).c_str());
        while(*ptr_end && *ptr_end == TJS_W('/'))
            ++ptr_end;
        ptr = ptr_end;

        DIR *dirp;
        struct dirent *direntp;
        newname += "/";
        if((dirp = opendir(tTJSNarrowStringHolder(newname.c_str())))) {
            bool found = false;
            while((direntp = readdir(dirp)) != nullptr) {
                if(!_utf8_strcasecmp(walker, direntp->d_name)) {
                    newname += direntp->d_name;
                    found = true;
                    break;
                }
            }
            closedir(dirp);
            if(!found) {
                newname += ptr_cur;
                break;
            }
        } else {
            newname += ptr_cur;
            break;
        }
    }"""

    new_loop = """#if defined(__ANDROID__)
    {
        std::string probe = "/";
        probe += tTJSNarrowStringHolder(ptr).Buf;
        std::lock_guard<std::mutex> lock(g_androidPrefixMutex);
        for(const std::string &prefix : g_androidCasePrefixes) {
            if(probe.size() < prefix.size())
                continue;
            if(probe.size() > prefix.size() && probe[prefix.size()] != '/')
                continue;
            std::string head = probe.substr(0, prefix.size());
            if(!_utf8_strcasecmp(head.c_str(), prefix.c_str())) {
                newname = ttstr(prefix.c_str());
                // Advance ptr past the matched UTF-16 prefix (minus leading '/').
                ttstr matched(prefix.c_str());
                size_t advance = matched.length() > 0 ? matched.length() - 1 : 0;
                ptr += advance;
                while(*ptr && *ptr == TJS_W('/'))
                    ++ptr;
                break;
            }
        }
    }
#endif
    while(*ptr) {
        const tjs_char *ptr_end = ptr;
        while(*ptr_end && *ptr_end != TJS_W('/'))
            ++ptr_end;
        if(ptr_end == ptr)
            break;
        const tjs_char *ptr_cur = ptr;
        size_t comp_len = static_cast<size_t>(ptr_end - ptr);
        tTJSNarrowStringHolder walker(ttstr(ptr, comp_len).c_str());
        while(*ptr_end && *ptr_end == TJS_W('/'))
            ++ptr_end;
        ptr = ptr_end;

        DIR *dirp;
        struct dirent *direntp;
        newname += "/";
        if((dirp = opendir(tTJSNarrowStringHolder(newname.c_str())))) {
            bool found = false;
            while((direntp = readdir(dirp)) != nullptr) {
                if(!_utf8_strcasecmp(walker, direntp->d_name)) {
                    newname += direntp->d_name;
                    found = true;
                    break;
                }
            }
            closedir(dirp);
            if(!found) {
                newname += ptr_cur;
                break;
            }
        } else {
            // On Android, parent dirs like /, /mnt, /mnt/media_rw, /storage are
            // unlistable under SELinux even when deeper dirs are accessible.
            // Keep advancing one component at a time instead of aborting early.
            newname += ttstr(ptr_cur, comp_len);
        }
    }"""

    if old_loop not in text:
        raise RuntimeError(f"Expected POSIX path walk loop in {fm}")
    text = text.replace(old_loop, new_loop, 1)
    fm.write_text(text, encoding="utf-8")
    print(f"Patched {fm}")


def patch_android_window_props(root: pathlib.Path) -> None:
    sdl_host = root / "cpp" / "core" / "environ" / "sdl3" / "SdlHost.cpp"
    text = sdl_host.read_text(encoding="utf-8")
    if "requestedFullScreen" not in text:
        old_fields = """#ifdef __ANDROID__
            int requestedLeft = 0, requestedTop = 0;"""
        new_fields = """#ifdef __ANDROID__
            int requestedLeft = 0, requestedTop = 0;
            bool requestedFullScreen = false;
            bool requestedStayOnTop = false;
            bool requestedFocusable = true;"""
        if old_fields not in text:
            raise RuntimeError(f"Expected Android field block in {sdl_host}")
        text = text.replace(old_fields, new_fields, 1)

        old_methods = """            void SetBorderStyle(tTVPBorderStyle style) override {
                if(style < bsNone || style > bsSizeToolWin)
                    TVPThrowExceptionMessage(
                        TJS_W("Invalid window border style"));
                check(SDL_SetWindowBordered(window.get(), style != bsNone));
                check(SDL_SetWindowResizable(window.get(),
                                             style == bsSizeable ||
                                                 style == bsSizeToolWin));
                borderStyle = style;
            }
            tTVPBorderStyle GetBorderStyle() const override {
                return borderStyle;
            }
            void SetStayOnTop(bool enabled) override {
                check(SDL_SetWindowAlwaysOnTop(window.get(), enabled));
            }
            bool GetStayOnTop() const override {
                return SDL_GetWindowFlags(window.get()) &
                    SDL_WINDOW_ALWAYS_ON_TOP;
            }
            void SetFullScreenMode(bool enabled) override {
                check(SDL_SetWindowFullscreen(window.get(), enabled));
                dirty = true;
            }
            bool GetFullScreenMode() const override {
                return SDL_GetWindowFlags(window.get()) & SDL_WINDOW_FULLSCREEN;
            }
            void SetFocusable(bool enabled) override {
                check(SDL_SetWindowFocusable(window.get(), enabled));
            }
            bool GetFocusable() const override {
                return !(SDL_GetWindowFlags(window.get()) &
                         SDL_WINDOW_NOT_FOCUSABLE);
            }"""

        new_methods = """            void SetBorderStyle(tTVPBorderStyle style) override {
                if(style < bsNone || style > bsSizeToolWin)
                    TVPThrowExceptionMessage(
                        TJS_W("Invalid window border style"));
#ifndef __ANDROID__
                check(SDL_SetWindowBordered(window.get(), style != bsNone));
                check(SDL_SetWindowResizable(window.get(),
                                             style == bsSizeable ||
                                                 style == bsSizeToolWin));
#endif
                borderStyle = style;
            }
            tTVPBorderStyle GetBorderStyle() const override {
                return borderStyle;
            }
            void SetStayOnTop(bool enabled) override {
#ifdef __ANDROID__
                requestedStayOnTop = enabled;
#else
                check(SDL_SetWindowAlwaysOnTop(window.get(), enabled));
#endif
            }
            bool GetStayOnTop() const override {
#ifdef __ANDROID__
                return requestedStayOnTop;
#else
                return SDL_GetWindowFlags(window.get()) &
                    SDL_WINDOW_ALWAYS_ON_TOP;
#endif
            }
            void SetFullScreenMode(bool enabled) override {
#ifdef __ANDROID__
                requestedFullScreen = enabled;
                dirty = true;
#else
                check(SDL_SetWindowFullscreen(window.get(), enabled));
                dirty = true;
#endif
            }
            bool GetFullScreenMode() const override {
#ifdef __ANDROID__
                return requestedFullScreen;
#else
                return SDL_GetWindowFlags(window.get()) & SDL_WINDOW_FULLSCREEN;
#endif
            }
            void SetFocusable(bool enabled) override {
#ifdef __ANDROID__
                requestedFocusable = enabled;
#else
                check(SDL_SetWindowFocusable(window.get(), enabled));
#endif
            }
            bool GetFocusable() const override {
#ifdef __ANDROID__
                return requestedFocusable;
#else
                return !(SDL_GetWindowFlags(window.get()) &
                         SDL_WINDOW_NOT_FOCUSABLE);
#endif
            }"""
        if old_methods not in text:
            raise RuntimeError(f"Expected window setter block in {sdl_host}")
        text = text.replace(old_methods, new_methods, 1)
        sdl_host.write_text(text, encoding="utf-8")
        print(f"Patched {sdl_host}")

    win_impl = root / "cpp" / "core" / "visual" / "impl" / "WindowImpl.cpp"
    wtext = win_impl.read_text(encoding="utf-8")
    old_guard = """void tTJSNI_Window::FullScreenGuard() const {
    if(_form) {
        if(_form->GetFullScreenMode())
            TVPThrowExceptionMessage(TVPInvalidPropertyInFullScreen);
    }
}"""
    new_guard = """void tTJSNI_Window::FullScreenGuard() const {
#ifndef __ANDROID__
    if(_form) {
        if(_form->GetFullScreenMode())
            TVPThrowExceptionMessage(TVPInvalidPropertyInFullScreen);
    }
#endif
}"""
    if "#ifndef __ANDROID__" not in wtext.split("FullScreenGuard()")[1][:160]:
        if old_guard not in wtext:
            raise RuntimeError(f"Expected FullScreenGuard in {win_impl}")
        win_impl.write_text(wtext.replace(old_guard, new_guard, 1), encoding="utf-8")
        print(f"Patched {win_impl}")


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("Usage: patch_sources.py <krkr2_source_dir>")
    root = pathlib.Path(sys.argv[1])
    patch_sdl3_portfile(root)
    patch_libiconv_port(root)
    patch_native_host(root)
    patch_android_main(root)
    patch_android_case_paths(root)
    patch_android_window_props(root)


if __name__ == "__main__":
    main()
