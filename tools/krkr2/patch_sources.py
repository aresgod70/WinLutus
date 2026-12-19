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


def patch_android_multi_window(root: pathlib.Path) -> None:
    sdl_host = root / "cpp" / "core" / "environ" / "sdl3" / "SdlHost.cpp"
    text = sdl_host.read_text(encoding="utf-8")
    if "AcquireAndroidWindow" in text:
        return

    replacements = [
        # 1. Forward declarations for Android shared-window overlay helpers
        (
            """        class Window;
        void PumpFrame();
        Window *focusedWindow = nullptr;
        Window *modalWindow = nullptr;""",
            """        class Window;
        void PumpFrame();
        Window *focusedWindow = nullptr;
        Window *modalWindow = nullptr;
#ifdef __ANDROID__
        std::shared_ptr<SDL_Window> AcquireAndroidWindow(const char *caption,
                                                         int w, int h,
                                                         SDL_WindowFlags flags);
        std::shared_ptr<SDL_Renderer>
        AcquireAndroidRenderer(SDL_Window *window, const char *driver);
        Window *BaseAndroidWindow();
        Window *TargetAndroidWindow();
        bool AnyVisibleAndroidWindowExcept(const Window *excluded);
        void MarkAndroidCompositionDirty();
        void SyncAndroidLogicalPresentation(const Window &base);
        void RestoreAndroidFocusIfNeeded();
        void PresentAndroidFrame(bool swap = true);
#endif""",
        ),
        # 2. Shared ownership for SDL_Window / SDL_Renderer handles
        (
            """            using WindowPtr =
                std::unique_ptr<SDL_Window, decltype(&SDL_DestroyWindow)>;
            using RendererPtr =
                std::unique_ptr<SDL_Renderer, decltype(&SDL_DestroyRenderer)>;""",
            """            using WindowPtr = std::shared_ptr<SDL_Window>;
            using RendererPtr = std::shared_ptr<SDL_Renderer>;""",
        ),
        (
            """            WindowPtr window{ nullptr, SDL_DestroyWindow };
            RendererPtr renderer{ nullptr, SDL_DestroyRenderer };""",
            """            WindowPtr window;
            RendererPtr renderer;""",
        ),
        # 3. Per-window min/max constraints on Android so secondary windows cannot clash
        (
            """#ifdef __ANDROID__
            int requestedLeft = 0, requestedTop = 0;
            bool requestedFullScreen = false;
            bool requestedStayOnTop = false;
            bool requestedFocusable = true;""",
            """#ifdef __ANDROID__
            int requestedLeft = 0, requestedTop = 0;
            int requestedMinWidth = 0, requestedMinHeight = 0;
            int requestedMaxWidth = 0, requestedMaxHeight = 0;
            bool requestedFullScreen = false;
            bool requestedStayOnTop = false;
            bool requestedFocusable = true;""",
        ),
        # 4. Reuse the single SDL_Window + SDL_Renderer on Android
        (
            """                window.reset(
                    SDL_CreateWindow(caption.c_str(), width, height, flags));
                check(window != nullptr);
                // Android, Wayland and Cocoa use GPU presentation to upload
                // the engine's CPU-rendered frames.
                const char *driver = "software";
                if(UsesCocoa())
                    driver = "metal";
                else if(wayland)
                    driver = "opengles2,opengl";
                else if(android)
                    driver = "opengles2";
                renderer.reset(SDL_CreateRenderer(window.get(), driver));
                check(renderer != nullptr);""",
            """#ifdef __ANDROID__
                if(android) {
                    window = AcquireAndroidWindow(caption.c_str(), width,
                                                  height, flags);
                    renderer =
                        AcquireAndroidRenderer(window.get(), "opengles2");
                } else
#endif
                {
                    window.reset(
                        SDL_CreateWindow(caption.c_str(), width, height, flags),
                        SDL_DestroyWindow);
                    check(window != nullptr);
                    // Android, Wayland and Cocoa use GPU presentation to upload
                    // the engine's CPU-rendered frames.
                    const char *driver = "software";
                    if(UsesCocoa())
                        driver = "metal";
                    else if(wayland)
                        driver = "opengles2,opengl";
                    else if(android)
                        driver = "opengles2";
                    renderer.reset(SDL_CreateRenderer(window.get(), driver),
                                   SDL_DestroyRenderer);
                    check(renderer != nullptr);
                }""",
        ),
        # 5. Overlay geometry, coordinate mapping, and composite rendering helpers
        (
            """            bool Live() const { return native != nullptr; }
            bool Main() const { return Live() && native->IsMainWindow(); }""",
            """            bool Live() const { return native != nullptr; }
            bool Main() const { return Live() && native->IsMainWindow(); }
            int LayerWidth() const { return layerWidth; }
            int LayerHeight() const { return layerHeight; }
#ifdef __ANDROID__
            bool IsAndroidOverlay() const {
                if(!android)
                    return false;
                const auto *base = BaseAndroidWindow();
                return base && base != this;
            }
            bool IsMinimized() const { return minimized; }
            bool IsDirty() const { return dirty; }
            void ClearDirty() {
                dirty = std::exchange(drawableCommitPending, false);
            }
            void FocusFromHost(bool active) { SetFocused(active); }
            SDL_FRect OverlayRect(const Window &base) const {
                const float bw =
                    static_cast<float>(std::max(1, base.layerWidth));
                const float bh =
                    static_cast<float>(std::max(1, base.layerHeight));
                const float ow = static_cast<float>(std::max(1, layerWidth));
                const float oh = static_cast<float>(std::max(1, layerHeight));
                float scale = std::min(1.0f, std::min(bw / ow, bh / oh));
                if(scale >= 1.0f && ow < bw * 0.45f && oh < bh * 0.45f) {
                    scale = std::min(1.5f,
                                     std::min((bw * 0.75f) / ow,
                                              (bh * 0.75f) / oh));
                }
                const float dw = ow * scale;
                const float dh = oh * scale;
                return { (bw - dw) * 0.5f, (bh - dh) * 0.5f, dw, dh };
            }
            bool ContainsWindowPoint(float wx, float wy) const {
                float lx = 0.0f, ly = 0.0f;
                WindowToLayer(wx, wy, lx, ly);
                return lx >= 0.0f && ly >= 0.0f && lx < layerWidth &&
                    ly < layerHeight;
            }
            bool UpdateFpsCounter(bool swap) {
                if(showFps && swap) {
                    const auto now = SDL_GetTicksNS();
                    const auto elapsed = now - fpsSample;
                    if(elapsed >= SDL_NS_PER_SECOND) {
                        displayedFps =
                            framesPresented * SDL_NS_PER_SECOND / elapsed;
                        framesPresented = 0;
                        fpsSample = now;
                        dirty = true;
                    }
                }
                return dirty;
            }
            void DrawFpsCounter() {
                if(!showFps)
                    return;
                check(SDL_SetRenderDrawColor(renderer.get(), 0, 0, 0, 255));
                const SDL_FRect background{ 0, 0, 88, 14 };
                check(SDL_RenderFillRect(renderer.get(), &background));
                check(SDL_SetRenderDrawColor(renderer.get(), 255, 255, 255,
                                             255));
                check(SDL_RenderDebugTextFormat(renderer.get(), 3, 3, "%u FPS",
                                                displayedFps));
            }
            void NotePresented() { ++framesPresented; }
            void DrawBaseContent(bool drawCursor) {
                auto *r = renderer.get();
                check(SDL_SetRenderDrawColor(r, 0, 0, 0, 255));
                check(SDL_RenderClear(r));
                if(texture) {
                    const SDL_FRect crop{
                        0, 0,
                        static_cast<float>(
                            std::min<unsigned>(layerWidth, textureWidth)),
                        static_cast<float>(
                            std::min<unsigned>(layerHeight, textureHeight))
                    };
                    check(SDL_RenderTexture(r, texture.get(), &crop, nullptr));
                }
                if(!videos.empty() || (drawCursor && showKeyboardCursor)) {
                    const SDL_Rect clip{ 0, 0, layerWidth, layerHeight };
                    check(SDL_SetRenderClipRect(r, &clip));
                    for(const auto &video : videos) {
                        if(video->visible && video->pictureVisible &&
                           video->picture && video->bounds.w > 0 &&
                           video->bounds.h > 0)
                            check(SDL_RenderTexture(r, video->picture.get(),
                                                    nullptr, &video->bounds));
                    }
                    if(drawCursor && showKeyboardCursor &&
                       MouseCursorState == mcsVisible) {
                        const float size = 6.0f + cursorScale * 18.0f;
                        const SDL_FPoint pointer[] = {
                            { float(mouseX), mouseY + size },
                            { float(mouseX), float(mouseY) },
                            { mouseX + size * (2.0f / 3.0f),
                              mouseY + size * (2.0f / 3.0f) },
                        };
                        check(SDL_SetRenderDrawColor(r, 255, 255, 255, 255));
                        check(SDL_RenderLines(r, pointer, 3));
                    }
                    check(SDL_SetRenderClipRect(r, nullptr));
                }
            }
            void DrawOverlayContent(const Window &base, bool drawScrim,
                                    bool drawCursor) {
                auto *r = renderer.get();
                if(drawScrim) {
                    check(SDL_SetRenderDrawBlendMode(r, SDL_BLENDMODE_BLEND));
                    check(SDL_SetRenderDrawColor(r, 0, 0, 0, 128));
                    const SDL_FRect scrim{
                        0.0f, 0.0f,
                        static_cast<float>(std::max(1, base.layerWidth)),
                        static_cast<float>(std::max(1, base.layerHeight))
                    };
                    check(SDL_RenderFillRect(r, &scrim));
                }
                const SDL_FRect dst = OverlayRect(base);
                check(SDL_SetRenderDrawBlendMode(r, SDL_BLENDMODE_NONE));
                check(SDL_SetRenderDrawColor(r, 24, 24, 24, 255));
                check(SDL_RenderFillRect(r, &dst));
                if(texture) {
                    const SDL_FRect crop{
                        0, 0,
                        static_cast<float>(
                            std::min<unsigned>(layerWidth, textureWidth)),
                        static_cast<float>(
                            std::min<unsigned>(layerHeight, textureHeight))
                    };
                    check(SDL_SetTextureScaleMode(texture.get(),
                                                  SDL_SCALEMODE_LINEAR));
                    check(SDL_RenderTexture(r, texture.get(), &crop, &dst));
                }
                if(!videos.empty() || (drawCursor && showKeyboardCursor)) {
                    const SDL_Rect clip{
                        static_cast<int>(std::floor(dst.x)),
                        static_cast<int>(std::floor(dst.y)),
                        std::max(1, static_cast<int>(std::ceil(dst.w))),
                        std::max(1, static_cast<int>(std::ceil(dst.h)))
                    };
                    const float sx =
                        dst.w / static_cast<float>(std::max(1, layerWidth));
                    const float sy =
                        dst.h / static_cast<float>(std::max(1, layerHeight));
                    check(SDL_SetRenderClipRect(r, &clip));
                    for(const auto &video : videos) {
                        if(video->visible && video->pictureVisible &&
                           video->picture && video->bounds.w > 0 &&
                           video->bounds.h > 0) {
                            const SDL_FRect vdst{
                                dst.x + video->bounds.x * sx,
                                dst.y + video->bounds.y * sy,
                                video->bounds.w * sx,
                                video->bounds.h * sy
                            };
                            check(SDL_RenderTexture(r, video->picture.get(),
                                                    nullptr, &vdst));
                        }
                    }
                    if(drawCursor && showKeyboardCursor &&
                       MouseCursorState == mcsVisible) {
                        const float size = 6.0f + cursorScale * 18.0f;
                        const float cx = dst.x + mouseX * sx;
                        const float cy = dst.y + mouseY * sy;
                        const SDL_FPoint pointer[] = {
                            { cx, cy + size },
                            { cx, cy },
                            { cx + size * (2.0f / 3.0f),
                              cy + size * (2.0f / 3.0f) },
                        };
                        check(SDL_SetRenderDrawColor(r, 255, 255, 255, 255));
                        check(SDL_RenderLines(r, pointer, 3));
                    }
                    check(SDL_SetRenderClipRect(r, nullptr));
                }
                check(SDL_SetRenderDrawBlendMode(r, SDL_BLENDMODE_BLEND));
                check(SDL_SetRenderDrawColor(r, 220, 220, 220, 180));
                const SDL_FRect border{ dst.x - 1.0f, dst.y - 1.0f,
                                        dst.w + 2.0f, dst.h + 2.0f };
                check(SDL_RenderRect(r, &border));
                check(SDL_SetRenderDrawBlendMode(r, SDL_BLENDMODE_NONE));
            }
#endif
            void LayerToWindow(float x, float y, float &wx, float &wy) const {
#ifdef __ANDROID__
                if(const auto *base = BaseAndroidWindow();
                   android && base && base != this) {
                    const auto rect = OverlayRect(*base);
                    const float bx = rect.x +
                        x * (rect.w /
                             static_cast<float>(std::max(1, layerWidth)));
                    const float by = rect.y +
                        y * (rect.h /
                             static_cast<float>(std::max(1, layerHeight)));
                    check(SDL_RenderCoordinatesToWindow(renderer.get(), bx, by,
                                                        &wx, &wy));
                    return;
                }
#endif
                check(SDL_RenderCoordinatesToWindow(renderer.get(), x, y, &wx,
                                                    &wy));
            }
            void WindowToLayer(float wx, float wy, float &x, float &y) const {
#ifdef __ANDROID__
                if(const auto *base = BaseAndroidWindow();
                   android && base && base != this) {
                    const auto rect = OverlayRect(*base);
                    float bx = 0.0f, by = 0.0f;
                    check(SDL_RenderCoordinatesFromWindow(renderer.get(), wx,
                                                          wy, &bx, &by));
                    x = (bx - rect.x) *
                        (static_cast<float>(std::max(1, layerWidth)) / rect.w);
                    y = (by - rect.y) *
                        (static_cast<float>(std::max(1, layerHeight)) / rect.h);
                    return;
                }
#endif
                check(SDL_RenderCoordinatesFromWindow(renderer.get(), wx, wy,
                                                      &x, &y));
            }""",
        ),
        # 6. SetCursorPos uses LayerToWindow
        (
            """            void SetCursorPos(tjs_int x, tjs_int y) override {
                float windowX, windowY;
                check(SDL_RenderCoordinatesToWindow(renderer.get(), x, y,
                                                    &windowX, &windowY));
                SDL_WarpMouseInWindow(window.get(), windowX, windowY);
                mouseX = x;
                mouseY = y;
            }""",
            """            void SetCursorPos(tjs_int x, tjs_int y) override {
                float windowX, windowY;
                LayerToWindow(static_cast<float>(x), static_cast<float>(y),
                              windowX, windowY);
                SDL_WarpMouseInWindow(window.get(), windowX, windowY);
                mouseX = x;
                mouseY = y;
            }""",
        ),
        # 7. Guard BringToFront, ShowWindowAsModal, SetVisible, SetCaption on Android
        (
            """            void BringToFront() override {
                check(SDL_RaiseWindow(window.get()));
            }
            void ShowWindowAsModal() override {
                if(modalWindow == this)
                    TVPThrowExceptionMessage(TJS_W("Window is already modal"));
                auto lifetime = shared_from_this();
                auto previousFocus = focusedWindow && focusedWindow != this
                    ? focusedWindow->shared_from_this()
                    : nullptr;
                if(previousFocus)
                    previousFocus->SetFocused(false);
                auto *previousModal = std::exchange(modalWindow, this);
                try {
                    SetVisible(true);
                    BringToFront();
                    while(Live() && GetVisible() && !Application->IsTarminate())
                        PumpFrame();
                } catch(...) {
                    modalWindow = previousModal;
                    throw;
                }
                modalWindow = previousModal;
                if(previousFocus && previousFocus->GetFormEnabled()) {
                    previousFocus->BringToFront();
                    previousFocus->SetFocused(
                        previousFocus->Owns(SDL_GetKeyboardFocus()));
                }
            }
            bool GetVisible() override { return visible; }
            void SetVisible(bool value) override {
                if(visible == value)
                    return;
                check(value ? SDL_ShowWindow(window.get())
                            : SDL_HideWindow(window.get()));
                UpdateVisibility(value);
            }
            const char *GetCaption() override { return caption.c_str(); }
            void SetCaption(const std::string &value) override {
                check(SDL_SetWindowTitle(window.get(), value.c_str()));
                caption = value;
            }""",
            """            void BringToFront() override {
#ifdef __ANDROID__
                if(android) {
                    MarkAndroidCompositionDirty();
                    if(!IsAndroidOverlay())
                        check(SDL_RaiseWindow(window.get()));
                    return;
                }
#endif
                check(SDL_RaiseWindow(window.get()));
            }
            void ShowWindowAsModal() override {
                if(modalWindow == this)
                    TVPThrowExceptionMessage(TJS_W("Window is already modal"));
                auto lifetime = shared_from_this();
                auto previousFocus = focusedWindow && focusedWindow != this
                    ? focusedWindow->shared_from_this()
                    : nullptr;
                if(previousFocus)
                    previousFocus->SetFocused(false);
                auto *previousModal = std::exchange(modalWindow, this);
                try {
                    SetVisible(true);
                    BringToFront();
                    while(Live() && GetVisible() && !Application->IsTarminate())
                        PumpFrame();
                } catch(...) {
                    modalWindow = previousModal;
#ifdef __ANDROID__
                    MarkAndroidCompositionDirty();
#endif
                    throw;
                }
                modalWindow = previousModal;
#ifdef __ANDROID__
                MarkAndroidCompositionDirty();
#endif
                if(previousFocus && previousFocus->GetFormEnabled()) {
                    previousFocus->BringToFront();
                    previousFocus->SetFocused(
                        previousFocus->Owns(SDL_GetKeyboardFocus()));
                }
#ifdef __ANDROID__
                else {
                    RestoreAndroidFocusIfNeeded();
                }
#endif
            }
            bool GetVisible() override { return visible; }
            void SetVisible(bool value) override {
                if(visible == value)
                    return;
#ifdef __ANDROID__
                if(android) {
                    if(value) {
                        if(SDL_GetWindowFlags(window.get()) &
                           SDL_WINDOW_HIDDEN)
                            check(SDL_ShowWindow(window.get()));
                    } else if(!AnyVisibleAndroidWindowExcept(this)) {
                        check(SDL_HideWindow(window.get()));
                    }
                    UpdateVisibility(value);
                    return;
                }
#endif
                check(value ? SDL_ShowWindow(window.get())
                            : SDL_HideWindow(window.get()));
                UpdateVisibility(value);
            }
            const char *GetCaption() override { return caption.c_str(); }
            void SetCaption(const std::string &value) override {
#ifdef __ANDROID__
                if(!IsAndroidOverlay())
#endif
                    check(SDL_SetWindowTitle(window.get(), value.c_str()));
                caption = value;
            }""",
        ),
        # 8. Virtualize min/max size per window on Android
        (
            """            void SetMinSize(tjs_int w, tjs_int h) override {
                // SDL records Android size constraints even though the final
                // native resize cannot be performed on this Activity.
                const bool applied =
                    SDL_SetWindowMinimumSize(window.get(), w, h);
                check(applied ||
                      (android && w == GetMinWidth() && h == GetMinHeight()));
            }
            void SetMaxSize(tjs_int w, tjs_int h) override {
                const bool applied =
                    SDL_SetWindowMaximumSize(window.get(), w, h);
                check(applied ||
                      (android && w == GetMaxWidth() && h == GetMaxHeight()));
            }
            void SetMinWidth(tjs_int w) override {
                SetMinSize(w, GetMinHeight());
            }
            void SetMinHeight(tjs_int h) override {
                SetMinSize(GetMinWidth(), h);
            }
            void SetMaxWidth(tjs_int w) override {
                SetMaxSize(w, GetMaxHeight());
            }
            void SetMaxHeight(tjs_int h) override {
                SetMaxSize(GetMaxWidth(), h);
            }
            tjs_int GetMinWidth() const override {
                int w;
                check(SDL_GetWindowMinimumSize(window.get(), &w, nullptr));
                return w;
            }
            tjs_int GetMinHeight() const override {
                int h;
                check(SDL_GetWindowMinimumSize(window.get(), nullptr, &h));
                return h;
            }
            tjs_int GetMaxWidth() const override {
                int w;
                check(SDL_GetWindowMaximumSize(window.get(), &w, nullptr));
                return w;
            }
            tjs_int GetMaxHeight() const override {
                int h;
                check(SDL_GetWindowMaximumSize(window.get(), nullptr, &h));
                return h;
            }""",
            """            void SetMinSize(tjs_int w, tjs_int h) override {
#ifdef __ANDROID__
                if(w < 0 || h < 0)
                    TVPThrowExceptionMessage(
                        TJS_W("Window size must be non-negative"));
                requestedMinWidth = w;
                requestedMinHeight = h;
#else
                const bool applied =
                    SDL_SetWindowMinimumSize(window.get(), w, h);
                check(applied ||
                      (android && w == GetMinWidth() && h == GetMinHeight()));
#endif
            }
            void SetMaxSize(tjs_int w, tjs_int h) override {
#ifdef __ANDROID__
                if(w < 0 || h < 0)
                    TVPThrowExceptionMessage(
                        TJS_W("Window size must be non-negative"));
                requestedMaxWidth = w;
                requestedMaxHeight = h;
#else
                const bool applied =
                    SDL_SetWindowMaximumSize(window.get(), w, h);
                check(applied ||
                      (android && w == GetMaxWidth() && h == GetMaxHeight()));
#endif
            }
            void SetMinWidth(tjs_int w) override {
                SetMinSize(w, GetMinHeight());
            }
            void SetMinHeight(tjs_int h) override {
                SetMinSize(GetMinWidth(), h);
            }
            void SetMaxWidth(tjs_int w) override {
                SetMaxSize(w, GetMaxHeight());
            }
            void SetMaxHeight(tjs_int h) override {
                SetMaxSize(GetMaxWidth(), h);
            }
            tjs_int GetMinWidth() const override {
#ifdef __ANDROID__
                return requestedMinWidth;
#else
                int w;
                check(SDL_GetWindowMinimumSize(window.get(), &w, nullptr));
                return w;
#endif
            }
            tjs_int GetMinHeight() const override {
#ifdef __ANDROID__
                return requestedMinHeight;
#else
                int h;
                check(SDL_GetWindowMinimumSize(window.get(), nullptr, &h));
                return h;
#endif
            }
            tjs_int GetMaxWidth() const override {
#ifdef __ANDROID__
                return requestedMaxWidth;
#else
                int w;
                check(SDL_GetWindowMaximumSize(window.get(), &w, nullptr));
                return w;
#endif
            }
            tjs_int GetMaxHeight() const override {
#ifdef __ANDROID__
                return requestedMaxHeight;
#else
                int h;
                check(SDL_GetWindowMaximumSize(window.get(), nullptr, &h));
                return h;
#endif
            }""",
        ),
        # 9. InvalidateClose notifies composite renderer & restores focus if needed
        (
            """                texture.reset();
                renderer.reset();
                window.reset();
            }""",
            """                texture.reset();
                renderer.reset();
                window.reset();
#ifdef __ANDROID__
                MarkAndroidCompositionDirty();
                RestoreAndroidFocusIfNeeded();
#endif
            }""",
        ),
        # 10. Capture uses composite frame on Android
        (
            """                dirty = true;
                Present(false);""",
            """                dirty = true;
#ifdef __ANDROID__
                if(android) {
                    MarkAndroidCompositionDirty();
                    PresentAndroidFrame(false);
                } else
#endif
                Present(false);""",
        ),
        # 11. Window::Handle guards for shared Android SDL_Window
        (
            """                    case SDL_EVENT_WINDOW_SHOWN:
                    case SDL_EVENT_WINDOW_HIDDEN:
                        if(event.window.windowID == id)
                            UpdateVisibility(
                                !(SDL_GetWindowFlags(window.get()) &
                                  SDL_WINDOW_HIDDEN));
                        break;
                    case SDL_EVENT_WINDOW_MINIMIZED:
                    case SDL_EVENT_WINDOW_MAXIMIZED:
                    case SDL_EVENT_WINDOW_RESTORED:
                        if(event.window.windowID == id) {
                            minimized =
                                event.type == SDL_EVENT_WINDOW_MINIMIZED;
                            if(minimized) {
                                droppedFiles.clear();
                                QueueTouchCancellation();
                            }
                            SetFocused(SDL_GetWindowFlags(window.get()) &
                                       SDL_WINDOW_INPUT_FOCUS);
                            dirty = true;
                        }
                        break;
                    case SDL_EVENT_WINDOW_RESIZED:
                        if(event.window.windowID == id) {
                            if(!android) {
                                width = event.window.data1;
                                height = event.window.data2;
                            }
                            dirty = true;
                            drawableCommitPending = wayland;
                            UpdatePresentation();
                            TVPPostInputEvent(
                                new tTVPOnResizeInputEvent(native));
                        }
                        break;
                    case SDL_EVENT_WINDOW_EXPOSED:
                    case SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED:
                    case SDL_EVENT_WINDOW_DISPLAY_SCALE_CHANGED:
                    case SDL_EVENT_WINDOW_ENTER_FULLSCREEN:
                    case SDL_EVENT_WINDOW_LEAVE_FULLSCREEN:
                        if(event.window.windowID == id) {
                            if(!texture)
                                RequestRepaint();
                            dirty = true;
                            drawableCommitPending = wayland;
                            UpdatePresentation();
                        }
                        break;
#ifdef __ANDROID__
                    case SDL_EVENT_WILL_ENTER_BACKGROUND:
                        SetFocused(false);
                        break;
                    case SDL_EVENT_DID_ENTER_FOREGROUND:
                        SetFocused(SDL_GetWindowFlags(window.get()) &
                                   SDL_WINDOW_INPUT_FOCUS);
                        dirty = true;
                        break;""",
            """                    case SDL_EVENT_WINDOW_SHOWN:
                    case SDL_EVENT_WINDOW_HIDDEN:
#ifndef __ANDROID__
                        if(event.window.windowID == id)
                            UpdateVisibility(
                                !(SDL_GetWindowFlags(window.get()) &
                                  SDL_WINDOW_HIDDEN));
#endif
                        break;
                    case SDL_EVENT_WINDOW_MINIMIZED:
                    case SDL_EVENT_WINDOW_MAXIMIZED:
                    case SDL_EVENT_WINDOW_RESTORED:
                        if(event.window.windowID == id) {
                            minimized =
                                event.type == SDL_EVENT_WINDOW_MINIMIZED;
                            if(minimized) {
                                droppedFiles.clear();
                                QueueTouchCancellation();
                            }
#ifdef __ANDROID__
                            if(minimized || this == TargetAndroidWindow())
#endif
                                SetFocused(SDL_GetWindowFlags(window.get()) &
                                           SDL_WINDOW_INPUT_FOCUS);
                            dirty = true;
                        }
                        break;
                    case SDL_EVENT_WINDOW_RESIZED:
                        if(event.window.windowID == id) {
                            if(!android) {
                                width = event.window.data1;
                                height = event.window.data2;
                            }
                            dirty = true;
                            drawableCommitPending = wayland;
                            UpdatePresentation();
#ifdef __ANDROID__
                            if(!IsAndroidOverlay())
#endif
                                TVPPostInputEvent(
                                    new tTVPOnResizeInputEvent(native));
                        }
                        break;
                    case SDL_EVENT_WINDOW_EXPOSED:
                    case SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED:
                    case SDL_EVENT_WINDOW_DISPLAY_SCALE_CHANGED:
                    case SDL_EVENT_WINDOW_ENTER_FULLSCREEN:
                    case SDL_EVENT_WINDOW_LEAVE_FULLSCREEN:
                        if(event.window.windowID == id) {
                            if(!texture)
                                RequestRepaint();
                            dirty = true;
                            drawableCommitPending = wayland;
                            UpdatePresentation();
                        }
                        break;
#ifdef __ANDROID__
                    case SDL_EVENT_WILL_ENTER_BACKGROUND:
                        SetFocused(false);
                        break;
                    case SDL_EVENT_DID_ENTER_FOREGROUND:
                        if(this == TargetAndroidWindow())
                            SetFocused(SDL_GetWindowFlags(window.get()) &
                                       SDL_WINDOW_INPUT_FOCUS);
                        dirty = true;
                        break;""",
        ),
        # 12. Finger touch coordinates go through WindowToLaye
        (
            """                            tjs_int surfaceWidth, surfaceHeight;
                            GetWinSize(surfaceWidth, surfaceHeight);
                            check(SDL_RenderCoordinatesFromWindow(
                                renderer.get(), touch.x * surfaceWidth,
                                touch.y * surfaceHeight, &touch.x, &touch.y));""",
            """                            tjs_int surfaceWidth, surfaceHeight;
                            GetWinSize(surfaceWidth, surfaceHeight);
                            WindowToLayer(touch.x * surfaceWidth,
                                          touch.y * surfaceHeight, touch.x,
                                          touch.y);""",
        ),
        # 13. UpdatePresentation, UpdateVisibility, WindowPoint, SetPointe
        (
            """            void UpdatePresentation() {
                check(SDL_SetRenderLogicalPresentation(
                    renderer.get(), layerWidth, layerHeight,
                    SDL_LOGICAL_PRESENTATION_LETTERBOX));
                UpdateAttentionPoint();
            }

            void UpdateVisibility(bool shown) {
                if(visible == shown)
                    return;
                visible = shown;
                droppedFiles.clear();
                if(visible) {
                    RequestRepaint();
                    drawableCommitPending = wayland;
                } else
                    QueueTouchCancellation();
                SetFocused(SDL_GetWindowFlags(window.get()) &
                           SDL_WINDOW_INPUT_FOCUS);
                dirty = true;
            }""",
            """            void UpdatePresentation() {
#ifdef __ANDROID__
                if(android) {
                    if(!IsAndroidOverlay())
                        SyncAndroidLogicalPresentation(*this);
                    MarkAndroidCompositionDirty();
                    UpdateAttentionPoint();
                    return;
                }
#endif
                check(SDL_SetRenderLogicalPresentation(
                    renderer.get(), layerWidth, layerHeight,
                    SDL_LOGICAL_PRESENTATION_LETTERBOX));
                UpdateAttentionPoint();
            }

            void UpdateVisibility(bool shown) {
                if(visible == shown)
                    return;
                visible = shown;
                droppedFiles.clear();
                if(visible) {
                    RequestRepaint();
                    drawableCommitPending = wayland;
                } else
                    QueueTouchCancellation();
                SetFocused(SDL_GetWindowFlags(window.get()) &
                           SDL_WINDOW_INPUT_FOCUS);
                dirty = true;
#ifdef __ANDROID__
                MarkAndroidCompositionDirty();
                if(!visible)
                    RestoreAndroidFocusIfNeeded();
#endif
            }""",
        ),
        (
            """            input::PointerPixel WindowPoint(float x, float y) const {
                input::PointerPosition point;
                check(SDL_RenderCoordinatesToWindow(renderer.get(), x, y,
                                                    &point.x, &point.y));
                return input::pointerPixel(point);
            }""",
            """            input::PointerPixel WindowPoint(float x, float y) const {
                input::PointerPosition point;
                LayerToWindow(x, y, point.x, point.y);
                return input::pointerPixel(point);
            }""",
        ),
        (
            """            bool SetPointer(float x, float y) {
                input::PointerPosition position;
                check(SDL_RenderCoordinatesFromWindow(
                    renderer.get(), x, y, &position.x, &position.y));""",
            """            bool SetPointer(float x, float y) {
                input::PointerPosition position;
                WindowToLayer(x, y, position.x, position.y);""",
        ),
        # 14. Session fields + Android helper implementations
        (
            """        struct Session {
            VideoSubsystem video;
            Gamepads gamepads;""",
            """        struct Session {
            VideoSubsystem video;
#ifdef __ANDROID__
            std::shared_ptr<SDL_Window> sharedWindow;
            std::shared_ptr<SDL_Renderer> sharedRenderer;
            int presentedWidth = 0;
            int presentedHeight = 0;
            bool compositionDirty = true;
#endif
            Gamepads gamepads;""",
        ),
        (
            """        Session *session = nullptr;

        void PumpFrame() {""",
            """        Session *session = nullptr;

#ifdef __ANDROID__
        std::shared_ptr<SDL_Window> AcquireAndroidWindow(const char *caption,
                                                         int w, int h,
                                                         SDL_WindowFlags flags) {
            if(!session->sharedWindow) {
                SDL_Window *created = SDL_CreateWindow(caption, w, h, flags);
                check(created != nullptr);
                session->sharedWindow.reset(created, SDL_DestroyWindow);
            }
            return session->sharedWindow;
        }

        std::shared_ptr<SDL_Renderer>
        AcquireAndroidRenderer(SDL_Window *window, const char *driver) {
            if(!session->sharedRenderer) {
                SDL_Renderer *created = SDL_CreateRenderer(window, driver);
                check(created != nullptr);
                session->sharedRenderer.reset(created, SDL_DestroyRenderer);
            }
            return session->sharedRenderer;
        }

        Window *BaseAndroidWindow() {
            if(!session)
                return nullptr;
            for(const auto &w : session->windows)
                if(w->Live() && w->GetVisible() && w->Main())
                    return w.get();
            for(const auto &w : session->windows)
                if(w->Live() && w->GetVisible())
                    return w.get();
            for(const auto &w : session->windows)
                if(w->Live() && w->Main())
                    return w.get();
            for(const auto &w : session->windows)
                if(w->Live())
                    return w.get();
            return nullptr;
        }

        Window *TargetAndroidWindow() {
            if(modalWindow && modalWindow->Live() && modalWindow->GetVisible())
                return modalWindow;
            if(focusedWindow && focusedWindow->Live() &&
               focusedWindow->GetVisible())
                return focusedWindow;
            if(session) {
                for(auto it = session->windows.rbegin();
                    it != session->windows.rend(); ++it) {
                    if((*it)->Live() && (*it)->GetVisible())
                        return it->get();
                }
            }
            return BaseAndroidWindow();
        }

        bool AnyVisibleAndroidWindowExcept(const Window *excluded) {
            if(!session)
                return false;
            for(const auto &w : session->windows)
                if(w.get() != excluded && w->Live() && w->GetVisible())
                    return true;
            return false;
        }

        void MarkAndroidCompositionDirty() {
            if(session)
                session->compositionDirty = true;
        }

        void SyncAndroidLogicalPresentation(const Window &base) {
            if(!session || !session->sharedRenderer)
                return;
            const int w = std::max(1, base.LayerWidth());
            const int h = std::max(1, base.LayerHeight());
            if(session->presentedWidth != w || session->presentedHeight != h) {
                check(SDL_SetRenderLogicalPresentation(
                    session->sharedRenderer.get(), w, h,
                    SDL_LOGICAL_PRESENTATION_LETTERBOX));
                session->presentedWidth = w;
                session->presentedHeight = h;
            }
        }

        void RestoreAndroidFocusIfNeeded() {
            if(!session || !session->sharedWindow || modalWindow ||
               focusedWindow)
                return;
            if(!(SDL_GetWindowFlags(session->sharedWindow.get()) &
                 SDL_WINDOW_INPUT_FOCUS))
                return;
            if(auto *target = TargetAndroidWindow())
                target->FocusFromHost(true);
        }

        bool IsAndroidTargetedEvent(Uint32 type) {
            switch(type) {
                case SDL_EVENT_WINDOW_CLOSE_REQUESTED:
                case SDL_EVENT_WINDOW_FOCUS_GAINED:
                case SDL_EVENT_KEY_DOWN:
                case SDL_EVENT_KEY_UP:
                case SDL_EVENT_TEXT_INPUT:
                case SDL_EVENT_WINDOW_MOUSE_LEAVE:
                case SDL_EVENT_MOUSE_MOTION:
                case SDL_EVENT_MOUSE_BUTTON_DOWN:
                case SDL_EVENT_MOUSE_BUTTON_UP:
                case SDL_EVENT_MOUSE_WHEEL:
                case SDL_EVENT_DROP_BEGIN:
                case SDL_EVENT_DROP_FILE:
                case SDL_EVENT_DROP_COMPLETE:
                case SDL_EVENT_FINGER_DOWN:
                case SDL_EVENT_FINGER_MOTION:
                case SDL_EVENT_FINGER_UP:
                case SDL_EVENT_FINGER_CANCELED:
                    return true;
                default:
                    return false;
            }
        }

        Window *ResolveAndroidPointerTarget(const SDL_Event &event) {
            if(modalWindow && modalWindow->Live() && modalWindow->GetVisible())
                return modalWindow;
            if(session &&
               (event.type == SDL_EVENT_MOUSE_BUTTON_DOWN ||
                event.type == SDL_EVENT_FINGER_DOWN)) {
                float wx = 0.0f, wy = 0.0f;
                if(event.type == SDL_EVENT_MOUSE_BUTTON_DOWN) {
                    wx = event.button.x;
                    wy = event.button.y;
                } else if(session->sharedWindow) {
                    int sw = 0, sh = 0;
                    SDL_GetWindowSize(session->sharedWindow.get(), &sw, &sh);
                    wx = event.tfinger.x * sw;
                    wy = event.tfinger.y * sh;
                }
                auto *base = BaseAndroidWindow();
                Window *hit = nullptr;
                for(auto it = session->windows.rbegin();
                    it != session->windows.rend(); ++it) {
                    auto *w = it->get();
                    if(!w->Live() || !w->GetVisible() || w == base)
                        continue;
                    if(w->ContainsWindowPoint(wx, wy)) {
                        hit = w;
                        break;
                    }
                }
                if(!hit && base && base->Live() && base->GetVisible())
                    hit = base;
                if(hit && hit != focusedWindow && session->sharedWindow &&
                   (SDL_GetWindowFlags(session->sharedWindow.get()) &
                    SDL_WINDOW_INPUT_FOCUS)) {
                    hit->FocusFromHost(true);
                }
                if(hit)
                    return hit;
            }
            return TargetAndroidWindow();
        }

        void PresentAndroidFrame(bool swap) {
            if(!session || !session->sharedRenderer)
                return;
            Window *base = BaseAndroidWindow();
            if(!base || !base->Live() || !base->GetVisible() ||
               base->IsMinimized())
                return;

            std::vector<Window *> overlays;
            for(const auto &w : session->windows) {
                if(w.get() == base || w.get() == modalWindow)
                    continue;
                if(w->Live() && w->GetVisible() && !w->IsMinimized())
                    overlays.push_back(w.get());
            }
            if(modalWindow && modalWindow != base && modalWindow->Live() &&
               modalWindow->GetVisible() && !modalWindow->IsMinimized()) {
                overlays.push_back(modalWindow);
            }

            bool needsRender =
                session->compositionDirty || base->UpdateFpsCounter(swap);
            for(Window *ov : overlays)
                needsRender |= ov->IsDirty();
            if(!needsRender)
                return;

            SyncAndroidLogicalPresentation(*base);
            base->DrawBaseContent(overlays.empty());
            for(std::size_t i = 0; i < overlays.size(); ++i) {
                overlays[i]->DrawOverlayContent(*base, i == 0,
                                                i + 1 == overlays.size());
            }
            if(swap) {
                base->DrawFpsCounter();
                check(SDL_RenderPresent(session->sharedRenderer.get()));
                base->NotePresented();
            }
            base->ClearDirty();
            for(Window *ov : overlays)
                ov->ClearDirty();
            session->compositionDirty = false;
        }
#endif

        void PumpFrame() {""",
        ),
        # 15. PumpFrame event routing and composite presentation on Android
        (
            """                        } else {
                            for(const auto &window : windows)
                                window->Handle(event);
                        }""",
            """                        } else {
#ifdef __ANDROID__
                            if(IsAndroidTargetedEvent(event.type)) {
                                if(auto *winTarget =
                                       ResolveAndroidPointerTarget(event))
                                    winTarget->Handle(event);
                            } else {
                                const auto snapshot = windows;
                                for(const auto &window : snapshot)
                                    window->Handle(event);
                            }
#else
                            for(const auto &window : windows)
                                window->Handle(event);
#endif
                        }""",
        ),
        (
            """            const auto snapshot = windows;
            for(const auto &window : snapshot) {
                window->TickVideos(now);
                window->Present();
            }""",
            """            const auto snapshot = windows;
            for(const auto &window : snapshot) {
                window->TickVideos(now);
#ifndef __ANDROID__
                window->Present();
#endif
            }
#ifdef __ANDROID__
            PresentAndroidFrame(true);
#endif""",
        ),
        # 16. DrawOnce uses composite frame on Android
        (
            """                if(session) {
                    const auto windows = session->windows;
                    for(const auto &window : windows)
                        window->Present();
                }""",
            """                if(session) {
#ifdef __ANDROID__
                    PresentAndroidFrame(true);
#else
                    const auto windows = session->windows;
                    for(const auto &window : windows)
                        window->Present();
#endif
                }""",
        ),
    ]

    for idx, (old, new) in enumerate(replacements, 1):
        if old not in text:
            raise RuntimeError(
                f"Expected SdlHost multi-window block #{idx} not found in {sdl_host}"
            )
        text = text.replace(old, new, 1)

    sdl_host.write_text(text, encoding="utf-8")
    print(f"Patched {sdl_host} (Android multi-window overlay support)")


def patch_android_exit(root: pathlib.Path) -> None:
    path = root / "cpp" / "core" / "environ" / "platform" / "Platform_android.cpp"
    text = path.read_text(encoding="utf-8")
    if "_exit(code);" in text:
        return

    old_exit = """    // GameActivity owns a dedicated process because engine globals are
    // initialized only once. The launcher and its persisted UI remain alive.
    std::exit(code);"""
    new_exit = """    // GameActivity owns a dedicated process because engine globals are
    // initialized only once. Use _exit() instead of std::exit() so global C++
    // static destructors (Oboe/SDL) cannot deadlock against the Android UI
    // thread's surfaceDestroyed() callback and leave :krkr2 as a frozen zombie.
    _exit(code);"""
    if old_exit not in text:
        raise RuntimeError(f"Expected TVPExitApplication std::exit block in {path}")
    path.write_text(text.replace(old_exit, new_exit, 1), encoding="utf-8")
    print(f"Patched {path} (use _exit in TVPExitApplication)")


def patch_transition_fallback(root: pathlib.Path) -> None:
    path = root / "cpp" / "core" / "visual" / "TransIntf.cpp"
    text = path.read_text(encoding="utf-8")
    if "falling back to crossfade" in text:
        return

    old_block = """    if(!holder) {
        static bool showed = false;
        if(!showed) {
            TVPShowSimpleMessageBox(
                TVPFormatMessage(TVPCannotFindTransHander, name),
                TJS_W("Warning"));
            showed = true;
        }
        holder = TVPTransHandlerProviders.Find(TJS_W("crossfade"));
    }"""
    new_block = """    if(!holder) {
        // Optional Windows extrans.dll handlers (turn, wave, mosaic, ripple,
        // rotatezoom, etc.) are unavailable on Android; log once and fall back
        // silently to crossfade instead of interrupting gameplay with a dialog.
        TVPAddLog(TVPFormatMessage(TVPCannotFindTransHander, name) +
                  TJS_W(" (falling back to crossfade)"));
        holder = TVPTransHandlerProviders.Find(TJS_W("crossfade"));
    }"""
    if old_block not in text:
        raise RuntimeError(f"Expected missing transition handler block in {path}")
    path.write_text(text.replace(old_block, new_block, 1), encoding="utf-8")
    print(f"Patched {path} (silent crossfade fallback for missing transitions)")


def patch_json_empty_key(root: pathlib.Path) -> None:
    path = root / "cpp" / "plugins" / "json" / "jsonPlugin.cpp"
    text = path.read_text(encoding="utf-8")
    if "if(name.IsEmpty())" in text:
        return

    old_loop = """                for(const auto &item : value.items()) {
                    tTJSVariant member;
                    VariantFromJson(item.value(), member);
                    const ttstr name{ item.key() };
                    target->PropSet(TJS_MEMBERENSURE, name.c_str(), nullptr,
                                    &member, target);
                }"""
    new_loop = """                for(const auto &item : value.items()) {
                    const ttstr name{ item.key() };
                    // TJS2 Dictionary cannot store empty-string keys (PropSet
                    // throws TJSIDExpected / "Specify an ID", whereas original
                    // Windows json.dll's PropSetByVS ignored empty keys).
                    if(name.IsEmpty())
                        continue;
                    tTJSVariant member;
                    VariantFromJson(item.value(), member);
                    target->PropSet(TJS_MEMBERENSURE, name.c_str(), nullptr,
                                    &member, target);
                }"""
    if old_loop not in text:
        raise RuntimeError(f"Expected JSON object loop in {path}")
    path.write_text(text.replace(old_loop, new_loop, 1), encoding="utf-8")
    print(f"Patched {path} (ignore empty JSON keys like original json.dll)")


def patch_dt_plugin(root: pathlib.Path) -> None:
    dt_cpp = root / "cpp" / "plugins" / "dt.cpp"
    dt_source = """#include "tp_stub.h"
#include "ncbind.hpp"
#include "Platform.h"

#define NCB_MODULE_NAME TJS_W("dt.dll")

namespace {

tjs_error DtYesNoBoxCallback(tTJSVariant *result, tjs_int numparams,
                             tTJSVariant **param, iTJSDispatch2 *) {
    ttstr message;
    ttstr caption;
    if(numparams >= 3 && param[0]->Type() != tvtString) {
        // DtYesNoBox(wnd, message, caption[, flag])
        if(param[1]->Type() != tvtVoid)
            message = *param[1];
        if(param[2]->Type() != tvtVoid)
            caption = *param[2];
    } else {
        // DtYesNoBox(message[, caption[, flag]])
        if(numparams >= 1 && param[0]->Type() != tvtVoid)
            message = *param[0];
        if(numparams >= 2 && param[1]->Type() != tvtVoid)
            caption = *param[1];
    }

    const int pressed = TVPShowSimpleMessageBoxYesNo(message, caption);
    if(result)
        *result = (pressed == 0) ? (tjs_int)1 : (tjs_int)0;
    return TJS_S_OK;
}

void RegisterGlobalIfMissing(iTJSDispatch2 *global, const tjs_char *name,
                             tTJSNativeClassMethodCallback cb) {
    tTJSVariant existing;
    if(TJS_SUCCEEDED(global->PropGet(TJS_MEMBERMUSTEXIST, name, nullptr,
                                     &existing, global)) &&
       existing.Type() != tvtVoid) {
        return;
    }
    iTJSDispatch2 *method = TJSCreateNativeClassMethod(cb);
    if(!method)
        return;
    tTJSVariant val(method);
    method->Release();
    global->PropSet(TJS_MEMBERENSURE | TJS_IGNOREPROP, name, nullptr, &val,
                    global);
}

void InitPlugin_DT() {
    iTJSDispatch2 *global = TVPGetScriptDispatch();
    if(!global)
        return;
    RegisterGlobalIfMissing(global, TJS_W("DtYesNoBox"), &DtYesNoBoxCallback);
    global->Release();
}

} // namespace

NCB_PRE_REGIST_CALLBACK(InitPlugin_DT);
"""
    if not dt_cpp.exists() or dt_cpp.read_text(encoding="utf-8") != dt_source:
        dt_cpp.write_text(dt_source, encoding="utf-8")
        print(f"Wrote {dt_cpp} (built-in dt.dll DtYesNoBox plugin)")

    cmake_path = root / "cpp" / "plugins" / "CMakeLists.txt"
    cmake_text = cmake_path.read_text(encoding="utf-8")
    if "    dt.cpp\n" not in cmake_text:
        anchor = "    win32dialog.cpp\n"
        if anchor not in cmake_text:
            raise RuntimeError(f"Expected win32dialog.cpp entry in {cmake_path}")
        cmake_path.write_text(
            cmake_text.replace(anchor, anchor + "    dt.cpp\n", 1),
            encoding="utf-8",
        )
        print(f"Patched {cmake_path} (added dt.cpp)")


def patch_text_stream_encoding(root: pathlib.Path) -> None:
    path = root / "cpp" / "core" / "base" / "TextStream.cpp"
    text = path.read_text(encoding="utf-8")
    if "isValidUtf8Bytes(" in text:
        return

    old_detect = """std::string checkTextEncoding(const void *buf, size_t size,
                              std::uint8_t &bomSize) {
    auto raw = static_cast<const unsigned char *>(buf);
    std::string encoding;
    // --- 检查 BOM ---
    if(size >= 2 && raw[0] == 0xFF && raw[1] == 0xFE) {
        // UTF-16LE BOM
        bomSize = 2;
        encoding = "UTF-16LE";
    } else if(size >= 2 && raw[0] == 0xFE && raw[1] == 0xFF) {
        // UTF-16BE BOM
        bomSize = 2;
        encoding = "UTF-16BE";
    } else if(size >= 3 && raw[0] == 0xEF && raw[1] == 0xBB && raw[2] == 0xBF) {
        // UTF-8 BOM
        bomSize = 3;
        encoding = "UTF-8";
    } else if(size >= 4 && raw[0] == 0xFF && raw[1] == 0xFE && raw[2] == 0x00 &&
              raw[3] == 0x00) {
        // UTF-32LE BOM
        bomSize = 4;
        encoding = "UTF-32LE";
    } else if(size >= 4 && raw[0] == 0x00 && raw[1] == 0x00 && raw[2] == 0xFE &&
              raw[3] == 0xFF) {
        // UTF-32BE BOM
        bomSize = 4;
        encoding = "UTF-32BE";
    } else {
        // ---------- 普通文本：用 uchardet 检测编码 ----------
        uchardet_t ud = uchardet_new();
        uchardet_handle_data(ud, reinterpret_cast<const char *>(raw), size);
        uchardet_data_end(ud);
        encoding = uchardet_get_charset(ud);
        uchardet_delete(ud);
        if(encoding == "SHIFT_JIS") {
            encoding = "cp932";
        } else if(encoding == "WINDOWS-1252") {
            encoding = "ASCII";
        }
    }

    return encoding;
}"""

    new_detect = """bool isValidUtf8Bytes(const unsigned char *data, size_t size) {
    size_t i = 0;
    while(i < size) {
        const unsigned char c = data[i];
        if(c < 0x80) {
            ++i;
        } else if((c & 0xE0) == 0xC0) {
            if(i + 1 >= size || (data[i + 1] & 0xC0) != 0x80)
                return false;
            const unsigned int cp =
                ((c & 0x1Fu) << 6) | (data[i + 1] & 0x3Fu);
            if(cp < 0x80)
                return false;
            i += 2;
        } else if((c & 0xF0) == 0xE0) {
            if(i + 2 >= size || (data[i + 1] & 0xC0) != 0x80 ||
               (data[i + 2] & 0xC0) != 0x80)
                return false;
            const unsigned int cp = ((c & 0x0Fu) << 12) |
                ((data[i + 1] & 0x3Fu) << 6) | (data[i + 2] & 0x3Fu);
            if(cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF))
                return false;
            i += 3;
        } else if((c & 0xF8) == 0xF0) {
            if(i + 3 >= size || (data[i + 1] & 0xC0) != 0x80 ||
               (data[i + 2] & 0xC0) != 0x80 || (data[i + 3] & 0xC0) != 0x80)
                return false;
            const unsigned int cp = ((c & 0x07u) << 18) |
                ((data[i + 1] & 0x3Fu) << 12) | ((data[i + 2] & 0x3Fu) << 6) |
                (data[i + 3] & 0x3Fu);
            if(cp < 0x10000 || cp > 0x10FFFF)
                return false;
            i += 4;
        } else {
            return false;
        }
    }
    return true;
}

bool isCjkEncodingName(const std::string &enc) {
    return enc == "cp932" || enc == "SHIFT_JIS" || enc == "GB18030" ||
        enc == "GBK" || enc == "BIG5" || enc == "EUC-JP" || enc == "EUC-KR" ||
        enc == "ISO-2022-JP" || enc == "UTF-16LE" || enc == "UTF-16BE";
}

std::string checkTextEncoding(const void *buf, size_t size,
                              std::uint8_t &bomSize,
                              std::string *fallbackEncoding = nullptr) {
    auto raw = static_cast<const unsigned char *>(buf);
    std::string encoding;
    if(fallbackEncoding)
        fallbackEncoding->clear();
    // --- 检查 BOM (4-byte BOMs before 2-byte UTF-16LE BOM) ---
    if(size >= 4 && raw[0] == 0xFF && raw[1] == 0xFE && raw[2] == 0x00 &&
       raw[3] == 0x00) {
        bomSize = 4;
        encoding = "UTF-32LE";
    } else if(size >= 4 && raw[0] == 0x00 && raw[1] == 0x00 && raw[2] == 0xFE &&
              raw[3] == 0xFF) {
        bomSize = 4;
        encoding = "UTF-32BE";
    } else if(size >= 2 && raw[0] == 0xFF && raw[1] == 0xFE) {
        bomSize = 2;
        encoding = "UTF-16LE";
    } else if(size >= 2 && raw[0] == 0xFE && raw[1] == 0xFF) {
        bomSize = 2;
        encoding = "UTF-16BE";
    } else if(size >= 3 && raw[0] == 0xEF && raw[1] == 0xBB && raw[2] == 0xBF) {
        bomSize = 3;
        encoding = "UTF-8";
    } else {
        bool allAscii = true;
        for(size_t i = 0; i < size; ++i) {
            if(raw[i] >= 0x80) {
                allAscii = false;
                break;
            }
        }
        if(allAscii)
            return "ASCII";
        if(isValidUtf8Bytes(raw, size))
            return "UTF-8";

        // Non-BOM, non-UTF-8 text with high bytes: use uchardet to distinguish
        // CJK encodings, but NEVER map WINDOWS-1252 to raw-byte ASCII (which
        // corrupts short Shift-JIS scripts like cg.ini into U+0080..U+00FF).
        uchardet_t ud = uchardet_new();
        uchardet_handle_data(ud, reinterpret_cast<const char *>(raw), size);
        uchardet_data_end(ud);
        std::string detected = uchardet_get_charset(ud);
        uchardet_delete(ud);
        if(detected == "SHIFT_JIS") {
            encoding = "cp932";
        } else if(isCjkEncodingName(detected)) {
            encoding = detected;
            if(fallbackEncoding)
                *fallbackEncoding = "cp932";
        } else {
            // Short Shift-JIS files are often mis-guessed by uchardet as
            // WINDOWS-1252 / ISO-8859-* / empty. Default to explicit
            // G_DefaultReadEncoding if non-UTF-8, otherwise cp932, keeping
            // uchardet's guess as fallback if strict cp932 decoding fails.
            if(!G_DefaultReadEncoding.empty() &&
               G_DefaultReadEncoding != "UTF-8" &&
               G_DefaultReadEncoding != "ASCII") {
                encoding = G_DefaultReadEncoding;
            } else {
                encoding = "cp932";
            }
            if(fallbackEncoding && !detected.empty() && detected != "ASCII" &&
               detected != "UTF-8" && detected != encoding) {
                *fallbackEncoding = detected;
            }
        }
    }

    return encoding;
}"""

    old_decode = """        std::uint8_t bomSize = 0;
        std::string encoding = checkTextEncoding(raw.data(), size, bomSize);
        raw.erase(raw.begin(), raw.begin() + bomSize);
        size = raw.size();
        if(size == 0)
            return;

        if(encoding.empty())
            encoding = G_DefaultReadEncoding; // 默认回退"""

    new_decode = """        std::uint8_t bomSize = 0;
        std::string fallbackEncoding;
        std::string encoding =
            checkTextEncoding(raw.data(), size, bomSize, &fallbackEncoding);
        raw.erase(raw.begin(), raw.begin() + bomSize);
        size = raw.size();
        if(size == 0)
            return;

        if(encoding.empty())
            encoding = G_DefaultReadEncoding; // 默认回退"""

    old_conv = """        // 其他文本字符
        try {
            std::wstring wide = boost::locale::conv::to_utf<wchar_t>(
                reinterpret_cast<const char *>(raw.data()),
                reinterpret_cast<const char *>(raw.data() + raw.size()),
                encoding);
            _buffer = boost::locale::conv::utf_to_utf<char16_t>(wide);
        } catch(const std::exception &e) {
            G_CoreLog.error(e.what());
            TVPThrowExceptionMessage(TJSNarrowToWideConversionError);
        }"""

    new_conv = """        // 其他文本字符: try strict decoding first so genuine single-byte
        // encodings (e.g. Windows-1252 translations) can fall back cleanly,
        // then fall back to lenient skip mode for stray invalid bytes.
        const auto *begin = reinterpret_cast<const char *>(raw.data());
        const auto *end = reinterpret_cast<const char *>(raw.data() + raw.size());
        try {
            std::wstring wide = boost::locale::conv::to_utf<wchar_t>(
                begin, end, encoding, boost::locale::conv::stop);
            _buffer = boost::locale::conv::utf_to_utf<char16_t>(wide);
            return;
        } catch(const std::exception &) {
        }
        if(!fallbackEncoding.empty()) {
            try {
                std::wstring wide = boost::locale::conv::to_utf<wchar_t>(
                    begin, end, fallbackEncoding, boost::locale::conv::stop);
                _buffer = boost::locale::conv::utf_to_utf<char16_t>(wide);
                return;
            } catch(const std::exception &) {
            }
        }
        try {
            std::wstring wide = boost::locale::conv::to_utf<wchar_t>(
                begin, end, encoding);
            _buffer = boost::locale::conv::utf_to_utf<char16_t>(wide);
        } catch(const std::exception &e) {
            G_CoreLog.error(e.what());
            TVPThrowExceptionMessage(TJSNarrowToWideConversionError);
        }"""

    for label, old, new in [
        ("checkTextEncoding", old_detect, new_detect),
        ("checkTextEncoding call", old_decode, new_decode),
        ("fallback conversion", old_conv, new_conv),
    ]:
        if old not in text:
            raise RuntimeError(f"Expected {label} block in {path}")
        text = text.replace(old, new, 1)

    path.write_text(text, encoding="utf-8")
    print(f"Patched {path} (robust UTF-8/Shift-JIS encoding detection)")


def patch_json_lenient_parser(root: pathlib.Path) -> None:
    plugin_path = root / "cpp" / "plugins" / "json" / "jsonPlugin.cpp"
    plugin_text = plugin_path.read_text(encoding="utf-8")
    if "json parse error in " not in plugin_text:
        old_parse_text = """    JsonValue ParseText(const std::string &text) {
        try {
            return krkr::json::Parse(text);
        } catch(const krkr::json::ParseError &) {
            TVPThrowExceptionMessage(
                TJS_W("JSONファイル のパースに失敗しました"));
            throw;
        }
    }"""
        new_parse_text = """    JsonValue ParseText(const std::string &text, const ttstr &source = {}) {
        try {
            return krkr::json::Parse(text);
        } catch(const krkr::json::ParseError &e) {
            const ttstr detail{ e.what() };
            if(!source.IsEmpty()) {
                TVPAddLog(TJS_W("json parse error in ") + source +
                          TJS_W(": ") + detail);
            } else {
                TVPAddLog(TJS_W("json parse error: ") + detail);
            }
            TVPThrowExceptionMessage(
                TJS_W("JSONファイル のパースに失敗しました"));
            throw;
        }
    }"""
        old_eval_storage = """        const JsonValue value = ParseText(ReadStorage(filename, utf8));"""
        new_eval_storage = """        const JsonValue value = ParseText(ReadStorage(filename, utf8), filename);"""
        if old_parse_text not in plugin_text:
            raise RuntimeError(f"Expected ParseText block in {plugin_path}")
        if old_eval_storage not in plugin_text:
            raise RuntimeError(f"Expected evalJSONStorage ParseText call in {plugin_path}")
        plugin_text = plugin_text.replace(old_parse_text, new_parse_text, 1)
        plugin_text = plugin_text.replace(old_eval_storage, new_eval_storage, 1)
        plugin_path.write_text(plugin_text, encoding="utf-8")
        print(f"Patched {plugin_path} (log detailed JSON parse errors)")

    fmt_path = root / "cpp" / "plugins" / "json" / "jsonFormat.cpp"
    fmt_text = fmt_path.read_text(encoding="utf-8")
    if "ch == '$'" in fmt_text:
        return

    replacements = [
        (
            """                Value Parse() {
                    Value value;
                    ParseValue(value);
                    return value;
                }

            private:""",
            """                Value Parse() {
                    const int ch = Next();
                    if(ch == EndOfText)
                        return Value(nullptr);
                    Unget();
                    Value value;
                    ParseValue(value);
                    return value;
                }

            private:
                [[noreturn]] void FailAt(const char *message) const {
                    size_t line = 1;
                    size_t col = 1;
                    const size_t limit = pos_ <= text_.size() ? pos_ : text_.size();
                    for(size_t i = 0; i < limit; ++i) {
                        if(text_[i] == '\\n') {
                            ++line;
                            col = 1;
                        } else if(text_[i] != '\\r') {
                            ++col;
                        }
                    }
                    const size_t start = limit > 24 ? limit - 24 : 0;
                    const size_t end =
                        (limit + 24 < text_.size()) ? (limit + 24) : text_.size();
                    std::string snippet;
                    for(size_t i = start; i < end; ++i) {
                        const unsigned char c = static_cast<unsigned char>(text_[i]);
                        if(c == '\\n')
                            snippet += "\\\\n";
                        else if(c == '\\r')
                            snippet += "\\\\r";
                        else if(c == '\\t')
                            snippet += "\\\\t";
                        else if(c < 0x20)
                            snippet += '?';
                        else
                            snippet += static_cast<char>(c);
                    }
                    std::string full = std::string(message) + " @line " +
                        std::to_string(line) + ":" + std::to_string(col) +
                        " near [" + snippet + "]";
                    throw ParseError(full);
                }""",
        ),
        (
            """                        } else if(ch == EndOfText || ch > ' ') {
                            return ch;
                        }""",
            """                        } else if(ch == 0xEF && pos_ + 1 < text_.size() &&
                                  static_cast<unsigned char>(text_[pos_]) == 0xBB &&
                                  static_cast<unsigned char>(text_[pos_ + 1]) == 0xBF) {
                            pos_ += 2;
                        } else if(ch == 0xE3 && pos_ + 1 < text_.size() &&
                                  static_cast<unsigned char>(text_[pos_]) == 0x80 &&
                                  static_cast<unsigned char>(text_[pos_ + 1]) == 0x80) {
                            pos_ += 2;
                        } else if(ch == EndOfText || ch > ' ') {
                            return ch;
                        }""",
        ),
        (
            """                        if(ch == EndOfText)
                            Fail("コメントが閉じていません");""",
            """                        if(ch == EndOfText)
                            FailAt("コメントが閉じていません");""",
        ),
        (
            """                        else
                            Fail("16進数のエスケープが不正です");""",
            """                        else {
                            if(ch != EndOfText)
                                Unget();
                            break;
                        }""",
        ),
        (
            """                        if(ch == EndOfText || ch == 0 || ch == '\\n' ||
                           ch == '\\r')
                            Fail("文字列が終端していません");""",
            """                        if(ch == EndOfText || ch == 0)
                            FailAt("文字列が終端していません");
                        // Original Windows json.dll's IFileStorage::addNextLine
                        // stripped CR/LF from every file line before parsing,
                        // so multi-line strings in .json files succeeded.
                        if(ch == '\\r' || ch == '\\n')
                            continue;""",
        ),
        (
            """                            case EndOfText:
                                Fail("文字列が終端していません");
                            default:
                                out += static_cast<char>(ch);
                                break;""",
            """                            case '\\r':
                                if(pos_ < text_.size() && text_[pos_] == '\\n')
                                    ++pos_;
                                break;
                            case '\\n':
                                break;
                            case EndOfText:
                                FailAt("文字列が終端していません");
                            default:
                                out += static_cast<char>(ch);
                                break;""",
        ),
        (
            """                void ParseNumber(int ch, Value &value) {
                    bool real = false;
                    std::string token;
                    while(IsNumberChar(ch)) {
                        if(ch == '.')
                            real = true;
                        token += static_cast<char>(ch);
                        ch = Get();
                    }
                    Unget();
                    if(real) {
                        value = std::strtod(token.c_str(), nullptr);
                    } else {
                        // The original plugin never inspects the exponent, so
                        // "1e5" stops at 'e' and stays an integer.
                        value = static_cast<std::int64_t>(
                            std::strtoll(token.c_str(), nullptr, 10));
                    }
                }""",
            """                void ParseNumber(int ch, Value &value) {
                    if(ch == '0' && pos_ < text_.size() &&
                       (text_[pos_] == 'x' || text_[pos_] == 'X')) {
                        Get();
                        std::string hex;
                        for(;;) {
                            const int h = Get();
                            if((h >= '0' && h <= '9') ||
                               (h >= 'a' && h <= 'f') ||
                               (h >= 'A' && h <= 'F')) {
                                hex += static_cast<char>(h);
                            } else {
                                if(h != EndOfText)
                                    Unget();
                                break;
                            }
                        }
                        value = static_cast<std::int64_t>(
                            std::strtoull(hex.c_str(), nullptr, 16));
                        return;
                    }
                    bool real = false;
                    std::string token;
                    while(IsNumberChar(ch)) {
                        if(ch == '.')
                            real = true;
                        token += static_cast<char>(ch);
                        ch = Get();
                    }
                    Unget();
                    if(real) {
                        value = std::strtod(token.c_str(), nullptr);
                    } else {
                        // The original plugin never inspects the exponent, so
                        // "1e5" stops at 'e' and stays an integer.
                        value = static_cast<std::int64_t>(
                            std::strtoll(token.c_str(), nullptr, 10));
                    }
                }""",
        ),
        (
            """                    else
                        Fail("不明なキーワードです");""",
            """                    else
                        FailAt("不明なキーワードです");""",
        ),
        (
            """                static std::string KeyString(const Value &key) {""",
            """                std::string KeyString(const Value &key) const {""",
        ),
        (
            """                    Fail("キーには文字列が必要です");""",
            """                    FailAt("キーには文字列が必要です");""",
        ),
        (
            """                        if(ch == EndOfText)
                            Fail("オブジェクトは '}' で終了する必要があります");
                        if(ch == '}')
                            return;
                        if(ch == ',' || ch == ';') {
                            Unget();
                        } else {
                            Unget();
                            Value key;
                            ParseValue(key);
                            ch = Next();
                            if(ch == '=') {
                                if(Get() != '>')
                                    Unget();
                            } else if(ch != ':') {
                                Fail("キーの後には ':' または '=' または '=>' "
                                     "が必要です");
                            }
                            Value member;
                            ParseValue(member);
                            value[KeyString(key)] = std::move(member);
                        }
                        switch(Next()) {
                            case ';':
                            case ',':
                                break;
                            case '}':
                                return;
                            default:
                                Fail("',' または ';' または '}' が必要です");
                        }""",
            """                        if(ch == EndOfText)
                            FailAt("オブジェクトは '}' で終了する必要があります");
                        if(ch == '}')
                            return;
                        if(ch == ',' || ch == ';') {
                            Unget();
                        } else {
                            Value key;
                            if(ch == '"' || ch == '\\'' || IsNumberFirst(ch) ||
                               ch == '{' || ch == '[') {
                                Unget();
                                ParseValue(key);
                            } else {
                                // Allow unquoted identifier keys (e.g. foo: 1)
                                std::string bare;
                                bare += static_cast<char>(ch);
                                for(;;) {
                                    const int k = Get();
                                    if(k == EndOfText || k <= ' ' || k == ':' ||
                                       k == '=' || k == ',' || k == ';' ||
                                       k == '}' || k == ']') {
                                        if(k != EndOfText)
                                            Unget();
                                        break;
                                    }
                                    bare += static_cast<char>(k);
                                }
                                key = std::move(bare);
                            }
                            ch = Next();
                            if(ch == '=') {
                                if(Get() != '>')
                                    Unget();
                            } else if(ch != ':') {
                                FailAt("キーの後には ':' または '=' または '=>' "
                                       "が必要です");
                            }
                            Value member;
                            ParseValue(member);
                            value[KeyString(key)] = std::move(member);
                        }
                        switch(Next()) {
                            case ';':
                            case ',':
                                break;
                            case '}':
                                return;
                            default:
                                FailAt("',' または ';' または '}' が必要です");
                        }""",
        ),
        (
            """                        if(ch == EndOfText)
                            Fail("配列は ']' で終了する必要があります");""",
            """                        if(ch == EndOfText)
                            FailAt("配列は ']' で終了する必要があります");""",
        ),
        (
            """                            default:
                                Fail("',' または ';' または ']' が必要です");""",
            """                            default:
                                FailAt("',' または ';' または ']' が必要です");""",
        ),
        (
            """                    } else {
                        Fail("不明な文字です");
                    }""",
            """                    } else if(ch == '$') {
                        // Delphi/KiriKiri hex integer literal (e.g. $EEEEEE)
                        std::string hex;
                        for(;;) {
                            const int h = Get();
                            if((h >= '0' && h <= '9') ||
                               (h >= 'a' && h <= 'f') ||
                               (h >= 'A' && h <= 'F')) {
                                hex += static_cast<char>(h);
                            } else {
                                if(h != EndOfText)
                                    Unget();
                                break;
                            }
                        }
                        if(hex.empty())
                            FailAt("16進数リテラルが不正です");
                        value = static_cast<std::int64_t>(
                            std::strtoull(hex.c_str(), nullptr, 16));
                    } else {
                        FailAt("不明な文字です");
                    }""",
        ),
    ]

    for idx, (old, new) in enumerate(replacements, 1):
        if old not in fmt_text:
            raise RuntimeError(f"Expected jsonFormat block #{idx} in {fmt_path}")
        fmt_text = fmt_text.replace(old, new, 1)

    fmt_path.write_text(fmt_text, encoding="utf-8")
    print(f"Patched {fmt_path} (lenient JSON dialect matching original json.dll)")


def patch_render_performance(root: pathlib.Path) -> None:
    """
    Accelerate KiriKiri2 software / 3D / mesh / perspective rendering on Android ARM64:
      1. ThreadImpl.cpp: TVPExecThreadTask uses `#pragma omp parallel for` without
         `-fopenmp` on core_utils_module, causing all multi-threaded rendering to
         run on 1 core. Replace with a zero-alloc persistent C++17 work-stealing pool.
      2. RenderManager.cpp & LayerBitmapIntf.cpp: clip 2-triangle AffineBlt /
         OperateTriangles and OperatePerspective to the quad's tight bounding box
         instead of allocating, warping, and blending the full screen rcclip per quad.
      3. ImageOps_native.cpp: add ARM64 NEON SIMD paths for bilinear and bicubic
         RGBA8 warp sampling (matching upstream's x86 SSE2 fast paths).
    """
    # 1. Persistent C++17 worker pool for TVPExecThreadTask
    thread_path = root / "cpp" / "core" / "utils" / "impl" / "ThreadImpl.cpp"
    thread_text = thread_path.read_text(encoding="utf-8")
    if "TVPFastThreadTaskPool" not in thread_text:
        old_inc = "#include <thread>"
        new_inc = """#include <atomic>
#include <condition_variable>
#include <exception>
#include <mutex>
#include <thread>
#include <vector>"""
        if old_inc not in thread_text:
            raise RuntimeError(f"Expected #include <thread> in {thread_path}")
        thread_text = thread_text.replace(old_inc, new_inc, 1)

        old_exec = """//---------------------------------------------------------------------------
void TVPExecThreadTask(int numThreads, TVP_THREAD_TASK_FUNC func) {
    if(numThreads == 1) {
        func(0);
        return;
    }
#if !defined(USING_THREADPOOL11)
#pragma omp parallel for schedule(static)
    for(int i = 0; i < numThreads; ++i)
        func(i);
#else
    static threadpool11::Pool pool;
    std::vector<std::future<void>> futures;
    for(int i = 0; i < numThreads; ++i) {
        futures.emplace_back(pool.postWork<void>(std::bind(func, i)));
    }
    for(auto &it : futures)
        it.get();
#endif"""
        new_exec = """//---------------------------------------------------------------------------
namespace {
    class TVPFastThreadTaskPool {
        std::mutex dispatchMutex;
        std::mutex wakeMutex;
        std::condition_variable wakeCv;
        std::mutex doneMutex;
        std::condition_variable doneCv;
        std::mutex errorMutex;
        std::exception_ptr firstError;
        std::vector<std::thread> workers;
        const std::function<void(int)> *activeFunc = nullptr;
        int activeTotal = 0;
        std::atomic<int> nextIndex{ 0 };
        std::atomic<int> activeWorkers{ 0 };
        std::uint64_t generation = 0;
        bool stopping = false;

        static thread_local bool inPoolTask;

        struct ScopeGuard {
            bool prev;
            ScopeGuard() : prev(inPoolTask) { inPoolTask = true; }
            ~ScopeGuard() { inPoolTask = prev; }
        };

        void recordError(std::exception_ptr err) {
            std::lock_guard<std::mutex> lk(errorMutex);
            if(!firstError)
                firstError = std::move(err);
        }

    public:
        TVPFastThreadTaskPool() {
            const int cores = std::max(1, static_cast<int>(std::thread::hardware_concurrency()));
            const int count = std::min(cores, static_cast<int>(TVPMaxThreadNum)) - 1;
            if(count <= 0)
                return;
            workers.reserve(count);
            for(int w = 0; w < count; ++w) {
                workers.emplace_back([this] {
                    inPoolTask = true;
                    std::uint64_t seen = 0;
                    for(;;) {
                        const std::function<void(int)> *fn = nullptr;
                        int total = 0;
                        {
                            std::unique_lock<std::mutex> lk(wakeMutex);
                            wakeCv.wait(lk, [&] { return stopping || generation != seen; });
                            if(stopping)
                                return;
                            seen = generation;
                            fn = activeFunc;
                            total = activeTotal;
                        }
                        try {
                            for(;;) {
                                const int idx = nextIndex.fetch_add(1, std::memory_order_relaxed);
                                if(idx >= total)
                                    break;
                                (*fn)(idx);
                            }
                        } catch(...) {
                            recordError(std::current_exception());
                        }
                        if(activeWorkers.fetch_sub(1, std::memory_order_acq_rel) == 1) {
                            std::lock_guard<std::mutex> dlk(doneMutex);
                            doneCv.notify_one();
                        }
                    }
                });
            }
        }

        void run(int numThreads, TVP_THREAD_TASK_FUNC func) {
            if(numThreads <= 1 || inPoolTask || workers.empty()) {
                for(int i = 0; i < numThreads; ++i)
                    func(i);
                return;
            }
            std::lock_guard<std::mutex> dl(dispatchMutex);
            ScopeGuard guard;
            firstError = nullptr;
            activeFunc = &func;
            activeTotal = numThreads;
            nextIndex.store(1, std::memory_order_relaxed);
            activeWorkers.store(static_cast<int>(workers.size()), std::memory_order_release);
            {
                std::lock_guard<std::mutex> lk(wakeMutex);
                ++generation;
            }
            wakeCv.notify_all();
            try {
                func(0);
                for(;;) {
                    const int idx = nextIndex.fetch_add(1, std::memory_order_relaxed);
                    if(idx >= numThreads)
                        break;
                    func(idx);
                }
            } catch(...) {
                recordError(std::current_exception());
            }
            if(activeWorkers.load(std::memory_order_acquire) > 0) {
                std::unique_lock<std::mutex> dlk(doneMutex);
                doneCv.wait(dlk, [&] {
                    return activeWorkers.load(std::memory_order_acquire) == 0;
                });
            }
            std::exception_ptr err = std::move(firstError);
            firstError = nullptr;
            if(err)
                std::rethrow_exception(err);
        }
    };
    thread_local bool TVPFastThreadTaskPool::inPoolTask = false;
} // namespace

void TVPExecThreadTask(int numThreads, TVP_THREAD_TASK_FUNC func) {
    if(numThreads <= 1) {
        if(numThreads == 1)
            func(0);
        return;
    }
    static TVPFastThreadTaskPool *pool = new TVPFastThreadTaskPool();
    pool->run(numThreads, func);"""
        if old_exec not in thread_text:
            raise RuntimeError(f"Expected TVPExecThreadTask block in {thread_path}")
        thread_text = thread_text.replace(old_exec, new_exec, 1)
        thread_path.write_text(thread_text, encoding="utf-8")
        print(f"Patched {thread_path} (persistent C++17 worker pool for TVPExecThreadTask)")

    # 2. Tight quad bounding-box clipping in OperateTriangles and OperatePerspective
    rm_path = root / "cpp" / "core" / "visual" / "RenderManager.cpp"
    rm_text = rm_path.read_text(encoding="utf-8")
    if "/* Winlator: quad bbox clip */" not in rm_text:
        old_tri = """            const uint8_t *sdata;
            int spitch = src->GetPitch();
            sdata = (const uint8_t *)src->GetPixelData();

            // upper-left, upper-right, bottom-right, bottom-left
            TVPImageOps::Quad pts_src = {
                TVPImageOps::Point(srcpt[0].x, srcpt[0].y),
                TVPImageOps::Point(srcpt[1].x + 1, srcpt[1].y),
                TVPImageOps::Point(srcpt[5].x + 1, srcpt[5].y + 1),
                TVPImageOps::Point(srcpt[2].x, srcpt[2].y + 1),
            };
            TVPImageOps::Quad pts_dst = {
                TVPImageOps::Point(dstpt[0].x - rcclip.left,
                                   dstpt[0].y - rcclip.top),
                TVPImageOps::Point(dstpt[1].x - rcclip.left,
                                   dstpt[1].y - rcclip.top),
                TVPImageOps::Point(dstpt[5].x - rcclip.left,
                                   dstpt[5].y - rcclip.top),
                TVPImageOps::Point(dstpt[2].x - rcclip.left,
                                   dstpt[2].y - rcclip.top),
            };"""
        new_tri = """            /* Winlator: quad bbox clip */
            const double qminX = std::min(std::min(dstpt[0].x, dstpt[1].x),
                                          std::min(dstpt[5].x, dstpt[2].x));
            const double qmaxX = std::max(std::max(dstpt[0].x, dstpt[1].x),
                                          std::max(dstpt[5].x, dstpt[2].x));
            const double qminY = std::min(std::min(dstpt[0].y, dstpt[1].y),
                                          std::min(dstpt[5].y, dstpt[2].y));
            const double qmaxY = std::max(std::max(dstpt[0].y, dstpt[1].y),
                                          std::max(dstpt[5].y, dstpt[2].y));
            tTVPRect quadBounds(
                static_cast<tjs_int>(std::floor(qminX)) - 1,
                static_cast<tjs_int>(std::floor(qminY)) - 1,
                static_cast<tjs_int>(std::ceil(qmaxX)) + 2,
                static_cast<tjs_int>(std::ceil(qmaxY)) + 2);
            tTVPRect drawRect;
            if(!TVPIntersectRect(&drawRect, rcclip, quadBounds))
                return;

            const uint8_t *sdata;
            int spitch = src->GetPitch();
            sdata = (const uint8_t *)src->GetPixelData();

            // upper-left, upper-right, bottom-right, bottom-left
            TVPImageOps::Quad pts_src = {
                TVPImageOps::Point(srcpt[0].x, srcpt[0].y),
                TVPImageOps::Point(srcpt[1].x + 1, srcpt[1].y),
                TVPImageOps::Point(srcpt[5].x + 1, srcpt[5].y + 1),
                TVPImageOps::Point(srcpt[2].x, srcpt[2].y + 1),
            };
            TVPImageOps::Quad pts_dst = {
                TVPImageOps::Point(dstpt[0].x - drawRect.left,
                                   dstpt[0].y - drawRect.top),
                TVPImageOps::Point(dstpt[1].x - drawRect.left,
                                   dstpt[1].y - drawRect.top),
                TVPImageOps::Point(dstpt[5].x - drawRect.left,
                                   dstpt[5].y - drawRect.top),
                TVPImageOps::Point(dstpt[2].x - drawRect.left,
                                   dstpt[2].y - drawRect.top),
            };"""
        if old_tri not in rm_text:
            raise RuntimeError(f"Expected OperateTriangles quad setup in {rm_path}")
        rm_text = rm_text.replace(old_tri, new_tri, 1)

        old_tri_warp = """            auto dst_img = [&] {
#ifdef USE_IMAGEOPS_AFFINE
                if(isSrcRect && checkQuadSquared(dstpt)) {
                    return TVPImageOps::WarpAffine(
                        src_img, rcclip.get_width(), rcclip.get_height(),
                        pts_src, pts_dst,
                        static_cast<TVPImageOps::Interpolation>(StretchType));
                }
#endif
                return TVPImageOps::WarpPerspective(
                    src_img, rcclip.get_width(), rcclip.get_height(), pts_src,
                    pts_dst,
                    static_cast<TVPImageOps::Interpolation>(StretchType));
            }();

            iTVPTexture2D *tmp = new tTVPSoftwareTexture2D_static(
                dst_img.data(), dst_img.pitch(), dst_img.width(),
                dst_img.height(), TVPTextureFormat::RGBA);
            tTVPRect rc(0, 0, dst_img.width(), dst_img.height());
            // \t\t\tif (rc.right > dst->GetWidth()) rc.right =
            // dst->GetWidth(); \t\t\tif (rc.bottom >
            // dst->GetHeight()) rc.bottom = dst->GetHeight();

            ((tTVPRenderMethod_Software *)method)
                ->DoRender(target, rcclip, target, rcclip, tmp, rc, nullptr,
                           rc);"""
        new_tri_warp = """            auto dst_img = [&] {
#ifdef USE_IMAGEOPS_AFFINE
                if(isSrcRect && checkQuadSquared(dstpt)) {
                    return TVPImageOps::WarpAffine(
                        src_img, drawRect.get_width(), drawRect.get_height(),
                        pts_src, pts_dst,
                        static_cast<TVPImageOps::Interpolation>(StretchType));
                }
#endif
                return TVPImageOps::WarpPerspective(
                    src_img, drawRect.get_width(), drawRect.get_height(), pts_src,
                    pts_dst,
                    static_cast<TVPImageOps::Interpolation>(StretchType));
            }();

            iTVPTexture2D *tmp = new tTVPSoftwareTexture2D_static(
                dst_img.data(), dst_img.pitch(), dst_img.width(),
                dst_img.height(), TVPTextureFormat::RGBA);
            tTVPRect rc(0, 0, dst_img.width(), dst_img.height());

            ((tTVPRenderMethod_Software *)method)
                ->DoRender(target, drawRect, target, drawRect, tmp, rc, nullptr,
                           rc);"""
        if old_tri_warp not in rm_text:
            raise RuntimeError(f"Expected OperateTriangles warp block in {rm_path}")
        rm_text = rm_text.replace(old_tri_warp, new_tri_warp, 1)

        old_persp = """            if(!processed) {
                const uint8_t *sdata;
                int spitch = src->GetPitch();
                sdata = (const uint8_t *)src->GetPixelData();
                TVPImageOps::ConstImageView src_img{
                    sdata, static_cast<int>(src->GetWidth()),
                    static_cast<int>(src->GetHeight()), spitch,
                    TVPImageOps::PixelFormat::RGBA8
                };

                // upper-left, upper-right, bottom-right, bottom-left
                TVPImageOps::Quad pts_src = {
                    TVPImageOps::Point(srcpt[0].x, srcpt[0].y),
                    TVPImageOps::Point(srcpt[1].x + 1, srcpt[1].y),
                    TVPImageOps::Point(srcpt[3].x + 1, srcpt[3].y + 1),
                    TVPImageOps::Point(srcpt[2].x, srcpt[2].y + 1)
                };
                TVPImageOps::Quad pts_dst = {
                    TVPImageOps::Point(dstpt[0].x - rcclip.left,
                                       dstpt[0].y - rcclip.top),
                    TVPImageOps::Point(dstpt[1].x - rcclip.left,
                                       dstpt[1].y - rcclip.top),
                    TVPImageOps::Point(dstpt[3].x - rcclip.left,
                                       dstpt[3].y - rcclip.top),
                    TVPImageOps::Point(dstpt[2].x - rcclip.left,
                                       dstpt[2].y - rcclip.top)
                };

                auto dst_img = TVPImageOps::WarpPerspective(
                    src_img, rcclip.get_width(), rcclip.get_height(), pts_src,
                    pts_dst,
                    static_cast<TVPImageOps::Interpolation>(StretchType));

                iTVPTexture2D *tmp = new tTVPSoftwareTexture2D_static(
                    dst_img.data(), dst_img.pitch(), dst_img.width(),
                    dst_img.height(), TVPTextureFormat::RGBA);
                tTVPRect rc(0, 0, dst_img.width(), dst_img.height());

                ((tTVPRenderMethod_Software *)method)
                    ->DoRender(target, rcclip, target, rcclip, tmp, rc, nullptr,
                               rc);
                tmp->Release();
            }"""
        new_persp = """            if(!processed) {
                const double qminX = std::min(std::min(dstpt[0].x, dstpt[1].x),
                                              std::min(dstpt[3].x, dstpt[2].x));
                const double qmaxX = std::max(std::max(dstpt[0].x, dstpt[1].x),
                                              std::max(dstpt[3].x, dstpt[2].x));
                const double qminY = std::min(std::min(dstpt[0].y, dstpt[1].y),
                                              std::min(dstpt[3].y, dstpt[2].y));
                const double qmaxY = std::max(std::max(dstpt[0].y, dstpt[1].y),
                                              std::max(dstpt[3].y, dstpt[2].y));
                tTVPRect quadBounds(
                    static_cast<tjs_int>(std::floor(qminX)) - 1,
                    static_cast<tjs_int>(std::floor(qminY)) - 1,
                    static_cast<tjs_int>(std::ceil(qmaxX)) + 2,
                    static_cast<tjs_int>(std::ceil(qmaxY)) + 2);
                tTVPRect drawRect;
                if(TVPIntersectRect(&drawRect, rcclip, quadBounds)) {
                    const uint8_t *sdata;
                    int spitch = src->GetPitch();
                    sdata = (const uint8_t *)src->GetPixelData();
                    TVPImageOps::ConstImageView src_img{
                        sdata, static_cast<int>(src->GetWidth()),
                        static_cast<int>(src->GetHeight()), spitch,
                        TVPImageOps::PixelFormat::RGBA8
                    };

                    // upper-left, upper-right, bottom-right, bottom-left
                    TVPImageOps::Quad pts_src = {
                        TVPImageOps::Point(srcpt[0].x, srcpt[0].y),
                        TVPImageOps::Point(srcpt[1].x + 1, srcpt[1].y),
                        TVPImageOps::Point(srcpt[3].x + 1, srcpt[3].y + 1),
                        TVPImageOps::Point(srcpt[2].x, srcpt[2].y + 1)
                    };
                    TVPImageOps::Quad pts_dst = {
                        TVPImageOps::Point(dstpt[0].x - drawRect.left,
                                           dstpt[0].y - drawRect.top),
                        TVPImageOps::Point(dstpt[1].x - drawRect.left,
                                           dstpt[1].y - drawRect.top),
                        TVPImageOps::Point(dstpt[3].x - drawRect.left,
                                           dstpt[3].y - drawRect.top),
                        TVPImageOps::Point(dstpt[2].x - drawRect.left,
                                           dstpt[2].y - drawRect.top)
                    };

                    auto dst_img = TVPImageOps::WarpPerspective(
                        src_img, drawRect.get_width(), drawRect.get_height(),
                        pts_src, pts_dst,
                        static_cast<TVPImageOps::Interpolation>(StretchType));

                    iTVPTexture2D *tmp = new tTVPSoftwareTexture2D_static(
                        dst_img.data(), dst_img.pitch(), dst_img.width(),
                        dst_img.height(), TVPTextureFormat::RGBA);
                    tTVPRect rc(0, 0, dst_img.width(), dst_img.height());

                    ((tTVPRenderMethod_Software *)method)
                        ->DoRender(target, drawRect, target, drawRect, tmp, rc,
                                   nullptr, rc);
                    tmp->Release();
                }
            }"""
        if old_persp not in rm_text:
            raise RuntimeError(f"Expected OperatePerspective warp block in {rm_path}")
        rm_text = rm_text.replace(old_persp, new_persp, 1)
        rm_path.write_text(rm_text, encoding="utf-8")
        print(f"Patched {rm_path} (tight quad bbox clipping in OperateTriangles & OperatePerspective)")

    # 3. Tight dirty rect in LayerBitmapIntf::AffineBlt when !clea
    lb_path = root / "cpp" / "core" / "visual" / "LayerBitmapIntf.cpp"
    lb_text = lb_path.read_text(encoding="utf-8")
    if "/* Winlator: tight AffineBlt bounds */" not in lb_text:
        old_ab = """    iTVPTexture2D *reftex = GetTexture();
    mgr->OperateTriangles(
        _method, 2, GetTextureForRender(_method->IsBlendTarget(), &destrect),
        reftex, destrect, dstpt, tRenderTexQuadArray(src_tex));
    if(updaterect)
        *updaterect = destrect;
    return true;"""
        new_ab = """    /* Winlator: tight AffineBlt bounds */
    tTVPRect triRect = destrect;
    {
        const double qminX = std::min(std::min(dstpt[0].x, dstpt[1].x),
                                      std::min(dstpt[2].x, dstpt[5].x));
        const double qmaxX = std::max(std::max(dstpt[0].x, dstpt[1].x),
                                      std::max(dstpt[2].x, dstpt[5].x));
        const double qminY = std::min(std::min(dstpt[0].y, dstpt[1].y),
                                      std::min(dstpt[2].y, dstpt[5].y));
        const double qmaxY = std::max(std::max(dstpt[0].y, dstpt[1].y),
                                      std::max(dstpt[2].y, dstpt[5].y));
        tTVPRect quadBounds(
            static_cast<tjs_int>(std::floor(qminX)) - 1,
            static_cast<tjs_int>(std::floor(qminY)) - 1,
            static_cast<tjs_int>(std::ceil(qmaxX)) + 2,
            static_cast<tjs_int>(std::ceil(qmaxY)) + 2);
        if(!TVPIntersectRect(&triRect, destrect, quadBounds)) {
            if(clear) {
                if(updaterect)
                    *updaterect = destrect;
                return true;
            }
            return false;
        }
    }
    iTVPTexture2D *reftex = GetTexture();
    mgr->OperateTriangles(
        _method, 2, GetTextureForRender(_method->IsBlendTarget(), &triRect),
        reftex, triRect, dstpt, tRenderTexQuadArray(src_tex));
    if(updaterect)
        *updaterect = clear ? destrect : triRect;
    return true;"""
        if old_ab not in lb_text:
            raise RuntimeError(f"Expected AffineBlt OperateTriangles block in {lb_path}")
        lb_text = lb_text.replace(old_ab, new_ab, 1)
        lb_path.write_text(lb_text, encoding="utf-8")
        print(f"Patched {lb_path} (tight AffineBlt clip/dirty rect)")

    # 4. ARM64 NEON SIMD fast paths in ImageOps_native.cpp
    io_path = root / "cpp" / "core" / "imageops" / "ImageOps_native.cpp"
    io_text = io_path.read_text(encoding="utf-8")
    if "#include <arm_neon.h>" not in io_text:
        old_io_inc = """#if defined(__SSE2__) || defined(_M_X64)
#include <emmintrin.h>
#endif"""
        new_io_inc = """#if defined(__SSE2__) || defined(_M_X64)
#include <emmintrin.h>
#elif defined(__ARM_NEON)
#include <arm_neon.h>
#endif"""
        if old_io_inc not in io_text:
            raise RuntimeError(f"Expected SSE2 include in {io_path}")
        io_text = io_text.replace(old_io_inc, new_io_inc, 1)

        old_lin = """                    std::memcpy(out, &pixel, 4);
                    return;
                }
            }
#endif
            const std::uint8_t zero[4]{};"""
        new_lin = """                    std::memcpy(out, &pixel, 4);
                    return;
                }
            }
#elif defined(__ARM_NEON)
            if constexpr(cn == 4 && mode == Interpolation::Linear) {
                if(x >= 0 && y >= 0 && x < src.width - 1 &&
                   y < src.height - 1) {
                    const auto *top = src.data + y * stride + x * 4;
                    const uint16x8_t u0 = vmovl_u8(vld1_u8(top));
                    const uint16x8_t u1 = vmovl_u8(vld1_u8(top + stride));
                    uint32x4_t acc = vmull_n_u16(
                        vget_low_u16(u0),
                        static_cast<uint16_t>((32 - fx) * (32 - fy)));
                    acc = vmlal_n_u16(acc, vget_high_u16(u0),
                                      static_cast<uint16_t>(fx * (32 - fy)));
                    acc = vmlal_n_u16(acc, vget_low_u16(u1),
                                      static_cast<uint16_t>((32 - fx) * fy));
                    acc = vmlal_n_u16(acc, vget_high_u16(u1),
                                      static_cast<uint16_t>(fx * fy));
                    const uint16x4_t shifted = vrshrn_n_u32(acc, 10);
                    const uint8x8_t packed =
                        vqmovn_u16(vcombine_u16(shifted, shifted));
                    const uint32_t pixel =
                        vget_lane_u32(vreinterpret_u32_u8(packed), 0);
                    std::memcpy(out, &pixel, 4);
                    return;
                }
            }
#endif
            const std::uint8_t zero[4]{};"""
        if old_lin not in io_text:
            raise RuntimeError(f"Expected Linear sample block in {io_path}")
        io_text = io_text.replace(old_lin, new_lin, 1)

        old_cub = """                return;
            }
#endif
            int sums[4]{};"""
        new_cub = """                return;
            }
#elif defined(__ARM_NEON)
            if constexpr(cn == 4) {
                if(x >= 1 && y >= 1 && x < src.width - 2 &&
                   y < src.height - 2) {
                    int32x4_t sum = vdupq_n_s32(0);
                    for(int row = 0; row < 4; ++row) {
                        const auto *input =
                            src.data + (y + row - 1) * stride + (x - 1) * 4;
                        const uint8x16_t p = vld1q_u8(input);
                        const int16x8_t lo =
                            vreinterpretq_s16_u16(vmovl_u8(vget_low_u8(p)));
                        const int16x8_t hi =
                            vreinterpretq_s16_u16(vmovl_u8(vget_high_u8(p)));
                        const short *wr = w.data() + row * 4;
                        sum = vmlal_n_s16(sum, vget_low_s16(lo), wr[0]);
                        sum = vmlal_n_s16(sum, vget_high_s16(lo), wr[1]);
                        sum = vmlal_n_s16(sum, vget_low_s16(hi), wr[2]);
                        sum = vmlal_n_s16(sum, vget_high_s16(hi), wr[3]);
                    }
                    const int16x4_t shifted = vqrshrn_n_s32(sum, 15);
                    const uint8x8_t packed =
                        vqmovun_s16(vcombine_s16(shifted, shifted));
                    const uint32_t pixel =
                        vget_lane_u32(vreinterpret_u32_u8(packed), 0);
                    std::memcpy(out, &pixel, 4);
                    return;
                }
            }
#endif
            int sums[4]{};"""
        if old_cub not in io_text:
            raise RuntimeError(f"Expected Cubic sample block in {io_path}")
        io_text = io_text.replace(old_cub, new_cub, 1)
        io_path.write_text(io_text, encoding="utf-8")
        print(f"Patched {io_path} (ARM64 NEON bilinear & bicubic warp sampling)")


def patch_old_kirikiri_class_vars(root: pathlib.Path) -> None:
    # Scripts written for Kirikiri 2.22 and older rely on class-level "var"
    # declarations going through inherited properties (old TJS2 behaviour);
    # enable that only when the game folder holds such an old engine exe.
    hdr = root / "cpp" / "core" / "tjs2" / "tjsInterCodeGen.h"
    text = hdr.read_text(encoding="utf-8")
    if "TJSClassVarAssignsExistingMember" not in text:
        old = """namespace TJS {
    class tTJSScriptBlock;
"""
        new = """namespace TJS {
    class tTJSScriptBlock;

    // When true, a class-level "var" whose name is already a member of the
    // object (e.g. an inherited property) is assigned through that member
    // instead of replacing it, as TJS2 did in Kirikiri 2.22 and earlier.
    extern bool TJSClassVarAssignsExistingMember;
"""
        if old not in text:
            raise RuntimeError(f"Expected TJS namespace opening in {hdr}")
        hdr.write_text(text.replace(old, new, 1), encoding="utf-8")
        print(f"Patched {hdr} (old TJS2 class var flag)")

    gen = root / "cpp" / "core" / "tjs2" / "tjsInterCodeGen.cpp"
    text = gen.read_text(encoding="utf-8")
    if "TJSClassVarAssignsExistingMember" not in text:
        old_ns = """namespace TJS // following is in the namespace
{
"""
        old_put = """            // create member on this
            tjs_int dp = PutData(tTJSVariant(name));
            PutCode(VM_SPDS, LEX_POS);"""
        new_put = """            // create member on this
            tjs_int dp = PutData(tTJSVariant(name));
            // VM_SPDE goes through an existing property (old TJS2
            // behaviour); VM_SPDS replaces it
            PutCode(TJSClassVarAssignsExistingMember ? VM_SPDE : VM_SPDS,
                    LEX_POS);"""
        if old_ns not in text or old_put not in text:
            raise RuntimeError(f"Expected class member var code in {gen}")
        text = text.replace(
            old_ns, old_ns + "    bool TJSClassVarAssignsExistingMember = false;\n\n", 1)
        gen.write_text(text.replace(old_put, new_put, 1), encoding="utf-8")
        print(f"Patched {gen} (old TJS2 class var assignment)")

    app = root / "cpp" / "core" / "environ" / "Application.cpp"
    text = app.read_text(encoding="utf-8")
    if "TVPDetectOldKirikiriScripts" in text:
        return
    old_inc = """#include <algorithm>
"""
    old_dbg = """#include "tjsDebug.h"
"""
    old_static = """static bool _project_startup = false;
"""
    old_start = """        TVPProjectDir = TVPNormalizeStorageName(path);
"""
    for anchor in (old_inc, old_dbg, old_static, old_start):
        if anchor not in text:
            raise RuntimeError(f"Expected {anchor.strip()!r} in {app}")
    helpers = """
// Kirikiri 2.22 and earlier ran class-level "var" declarations through
// existing properties of the object (for example a message layer class
// declaring "var face;" still set Layer.face). Later engines replace the
// property instead, so scripts written for the old engine draw wrongly.
// Detect the old engine from the version resource of the game's exe.
static bool TVPIsOldKirikiriExe(const std::filesystem::path &exe) {
    std::error_code ec;
    auto size = std::filesystem::file_size(exe, ec);
    if(ec || size < 1024 || size > 64 * 1024 * 1024)
        return false;
    std::ifstream in(exe, std::ios::binary);
    std::vector<char> data(size);
    if(!in.read(data.data(), (std::streamsize)size))
        return false;
    static const char tvp[] = "TVP(kirikiri)";
    if(std::search(data.begin(), data.end(), tvp, tvp + sizeof(tvp) - 1) ==
       data.end())
        return false;
    // "FileVersion" in UTF-16LE, followed by NULs and the value
    static const char key[] = "F\\0i\\0l\\0e\\0V\\0e\\0r\\0s\\0i\\0o\\0n\\0";
    auto it = std::search(data.begin(), data.end(), key, key + sizeof(key) - 1);
    if(it == data.end())
        return false;
    size_t pos = (it - data.begin()) + sizeof(key) - 1;
    while(pos + 1 < data.size() && data[pos] == 0 && data[pos + 1] == 0)
        pos += 2;
    int part[2] = { 0, 0 }, n = 0;
    for(; pos + 1 < data.size() && n < 2; pos += 2) {
        char ch = data[pos];
        if(data[pos + 1] != 0)
            break;
        if(ch >= '0' && ch <= '9')
            part[n] = part[n] * 10 + (ch - '0');
        else if(ch == '.' || ch == ',')
            n++;
        else
            break;
    }
    if(n < 1)
        return false;
    return part[0] < 2 || (part[0] == 2 && part[1] <= 22);
}

static void TVPDetectOldKirikiriScripts(const ttstr &nativedir) {
    std::error_code ec;
    std::filesystem::path dir(nativedir.AsStdString());
    if(!std::filesystem::is_directory(dir, ec))
        dir = dir.parent_path();
    for(const auto &entry : std::filesystem::directory_iterator(dir, ec)) {
        if(!entry.is_regular_file(ec))
            continue;
        std::string ext = entry.path().extension().string();
        std::transform(ext.begin(), ext.end(), ext.begin(), ::tolower);
        if(ext != ".exe" || !TVPIsOldKirikiriExe(entry.path()))
            continue;
        TJS::TJSClassVarAssignsExistingMember = true;
        TVPAddImportantLog(
            ttstr(TJS_W("(info) Kirikiri 2.22 or older exe found; class "
                        "variables assign existing members")));
        return;
    }
}
"""
    text = text.replace(old_inc, old_inc + "#include <filesystem>\n#include <fstream>\n", 1)
    text = text.replace(old_dbg, old_dbg + '#include "tjsInterCodeGen.h"\n', 1)
    text = text.replace(old_static, old_static + helpers, 1)
    text = text.replace(old_start, old_start + "        TVPDetectOldKirikiriScripts(path);\n", 1)
    app.write_text(text, encoding="utf-8")
    print(f"Patched {app} (detect Kirikiri 2.22 or older exe)")


def patch_flash_overlay(root: pathlib.Path) -> None:
    # VideoOverlay plays .swf movies (krflash.dll on Windows) with Ruffle in a
    # WebView over the game; see src/FlashOverlay.cpp and KrkrFlashOverlay.java.
    source = pathlib.Path(__file__).resolve().parent / "src" / "FlashOverlay.cpp"
    target = root / "cpp" / "core" / "environ" / "sdl3" / "android" / "FlashOverlay.cpp"
    text = source.read_text(encoding="utf-8").replace("\r\n", "\n")
    if not target.exists() or target.read_text(encoding="utf-8") != text:
        target.write_text(text, encoding="utf-8")
        print(f"Wrote {target}")

    cmake_path = root / "cpp" / "core" / "environ" / "CMakeLists.txt"
    cmake_text = cmake_path.read_text(encoding="utf-8")
    if "sdl3/android/FlashOverlay.cpp" not in cmake_text:
        anchor = "        sdl3/android/NativeHost.cpp\n"
        if anchor not in cmake_text:
            raise RuntimeError(f"Expected NativeHost.cpp entry in {cmake_path}")
        cmake_path.write_text(
            cmake_text.replace(anchor, anchor + "        sdl3/android/FlashOverlay.cpp\n", 1),
            encoding="utf-8",
        )
        print(f"Patched {cmake_path} (added FlashOverlay.cpp)")

    path = root / "cpp" / "core" / "visual" / "impl" / "VideoOvlImpl.cpp"
    text = path.read_text(encoding="utf-8")
    if "TVPCreateFlashOverlay" in text:
        return
    old_decl = "//---------------------------------------------------------------------------\nstatic std::vector<tTJSNI_VideoOverlay *> TVPVideoOverlayVector;"
    new_decl = (
        "extern void TVPCreateFlashOverlay(tTJSNI_VideoOverlay *owner,\n"
        "                                  struct IStream *stream,\n"
        "                                  const ttstr &parameters, uint64_t size,\n"
        "                                  class iTVPVideoOverlay **out);\n\n"
        + old_decl
    )
    old_open = "            if(Mode == vomLayer)\n                GetVideoLayerObject("
    new_open = (
        "            if(Mode != vomLayer && ext == TJS_W(\".swf\"))\n"
        "                TVPCreateFlashOverlay(EventQueue.GetOwner(), istream,\n"
        "                                      param, size, &VideoOverlay);\n"
        "            else if(Mode == vomLayer)\n                GetVideoLayerObject("
    )
    if old_decl not in text or old_open not in text:
        raise RuntimeError(f"Unexpected VideoOverlay::Open layout in {path}")
    text = text.replace(old_decl, new_decl, 1).replace(old_open, new_open, 1)
    path.write_text(text, encoding="utf-8")
    print(f"Patched {path} (.swf movies use FlashOverlay)")


def patch_android_stretch(root: pathlib.Path) -> None:
    """Stretch Screen: fill the screen instead of letterboxing (switch in the
    app's game menu, set through JNI). Touch mapping follows automatically,
    since it goes through SDL_RenderCoordinatesFromWindow."""
    sdl_host = root / "cpp" / "core" / "environ" / "sdl3" / "SdlHost.cpp"
    text = sdl_host.read_text(encoding="utf-8")
    if "g_winlutusStretchScreen" not in text:
        first_include = text.index("#include")
        text = (text[:first_include]
                + "#ifdef __ANDROID__\n#include <atomic>\n"
                  "extern std::atomic<bool> g_winlutusStretchScreen;\n"
                  "extern std::atomic<bool> g_winlutusStretchScreenChanged;\n"
                  "#endif\n"
                + text[first_include:])
        old_sync = """            if(session->presentedWidth != w || session->presentedHeight != h) {
                check(SDL_SetRenderLogicalPresentation(
                    session->sharedRenderer.get(), w, h,
                    SDL_LOGICAL_PRESENTATION_LETTERBOX));
                session->presentedWidth = w;
                session->presentedHeight = h;
            }"""
        new_sync = """            static int presentedStretch = -1;
            const int stretch = g_winlutusStretchScreen.load() ? 1 : 0;
            if(session->presentedWidth != w || session->presentedHeight != h ||
               presentedStretch != stretch) {
                check(SDL_SetRenderLogicalPresentation(
                    session->sharedRenderer.get(), w, h,
                    stretch ? SDL_LOGICAL_PRESENTATION_STRETCH
                            : SDL_LOGICAL_PRESENTATION_LETTERBOX));
                session->presentedWidth = w;
                session->presentedHeight = h;
                presentedStretch = stretch;
            }"""
        old_dirty = """            bool needsRender =
                session->compositionDirty || base->UpdateFpsCounter(swap);"""
        new_dirty = """            bool needsRender =
                session->compositionDirty || base->UpdateFpsCounter(swap);
            needsRender |= g_winlutusStretchScreenChanged.exchange(false);"""
        for old, new in ((old_sync, new_sync), (old_dirty, new_dirty)):
            if old not in text:
                raise RuntimeError(f"Expected presentation block in {sdl_host}")
            text = text.replace(old, new, 1)
        sdl_host.write_text(text, encoding="utf-8")
        print(f"Patched {sdl_host}")

    native_host = root / "cpp" / "core" / "environ" / "sdl3" / "android" / "NativeHost.cpp"
    ntext = native_host.read_text(encoding="utf-8")
    if "g_winlutusStretchScreen" not in ntext:
        ntext += """
#include <atomic>
#include <jni.h>
std::atomic<bool> g_winlutusStretchScreen{false};
std::atomic<bool> g_winlutusStretchScreenChanged{false};

extern "C" JNIEXPORT void JNICALL
Java_com_winlator_krkr2_KrkrGameActivity_setStretchScreen(JNIEnv *, jclass,
                                                           jboolean on) {
    g_winlutusStretchScreen = on == JNI_TRUE;
    g_winlutusStretchScreenChanged = true;
}
"""
        native_host.write_text(ntext, encoding="utf-8")
        print(f"Patched {native_host}")


def patch_async_close_query(root: pathlib.Path) -> None:
    """Allow games that defer super.onCloseQuery(true) (e.g. after a fade-out animation)
    to actually close the window instead of being silently dropped by !closePending."""
    sdl_host = root / "cpp" / "core" / "environ" / "sdl3" / "SdlHost.cpp"
    text = sdl_host.read_text(encoding="utf-8")
    marker = "// Winlator: allow deferred super.onCloseQuery(true)"
    if marker in text:
        return

    old = """            void OnCloseQueryCalled(bool allowed) override {
                if(!closePending)
                    return;
                closePending = false;"""
    new = f"""            void OnCloseQueryCalled(bool allowed) override {{
                {marker}
                if(!Live())
                    return;
                closePending = false;"""
    if old not in text:
        raise RuntimeError(f"Expected OnCloseQueryCalled block in {sdl_host}")
    sdl_host.write_text(text.replace(old, new, 1), encoding="utf-8")
    print(f"Patched {sdl_host}")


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
    patch_android_multi_window(root)
    patch_android_stretch(root)
    patch_android_exit(root)
    patch_transition_fallback(root)
    patch_json_empty_key(root)
    patch_dt_plugin(root)
    patch_text_stream_encoding(root)
    patch_json_lenient_parser(root)
    patch_render_performance(root)
    patch_flash_overlay(root)
    patch_old_kirikiri_class_vars(root)
    patch_async_close_query(root)


if __name__ == "__main__":
    main()
