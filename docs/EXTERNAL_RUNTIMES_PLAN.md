# External Engine Runtimes Plan (Ren'Py & Godot)

This document outlines the architecture and implementation plan for adding **Ren'Py** and **Godot** support to `winlator-vn` using **our own companion runtime APKs**, keeping the main `winlator-vn` APK lean while supporting multiple incompatible engine versions cleanly.

---

## 1. Why External Companion APKs?

Unlike KiriKiri2 (`libkrkr2.so`) or MKXP-Z (`libmkxp-z.so`), both Ren'Py and Godot have **hard version boundaries**:
- **Ren'Py 7.x** runs on **Python 2.7**, while **Ren'Py 8.x** runs on **Python 3** (and **8.6+** switches to **SDL3 + Python 3.12**). Compiled `.rpyc` bytecode and C-extensions cannot be mixed across major Python versions.
- **Godot 3.x** and **Godot 4.x** are completely different engines, and Godot 4 `.pck` files often require matching minor versions (e.g. 4.2 vs 4.3/4.4).
- Bundling 4–5 runtimes inside `winlator-vn` would add **150–250 MB** to the main APK.

Using **separate optional companion APKs** (built by us from official prebuilt binaries — **no C/C++ or NDK compilation required**):
- Keeps `winlator-vn` APK size unchanged.
- Lets users install only the runtimes they actually need.
- Avoids closed-source third-party plugins (JoiPlay), external update popups, and fragile third-party contracts.
- Gives full control over save paths, renderer flags, orientation, and touch/gamepad overlays.

---

## 2. Companion APK Matrix

| Runtime | Package Name | Target Games | Upstream Prebuilt Source |
|---|---|---|---|
| **Ren'Py 7.7** | `com.winlator.runtime.renpy7` | Ren'Py 6.x / 7.x (Python 2.7) | Official `renpy-7.7.1-rapt.zip` + `renpy-7.7.1-sdk.tar.bz2` |
| **Ren'Py 8.5** | `com.winlator.runtime.renpy85` | Ren'Py 8.0 – 8.5 (Python 3.9, SDL2) | Official `renpy-8.5.3-rapt.zip` + `renpy-8.5.3-sdk.tar.bz2` |
| **Ren'Py 8.6** | `com.winlator.runtime.renpy86` | Ren'Py 8.6+ (Python 3.12, SDL3) | Official `renpy-8.6.x-rapt.zip` + `renpy-8.6.x-sdk.tar.bz2` |
| **Godot 3** | `com.winlator.runtime.godot3` | Godot 3.x (`.pck` major = 3) | Official `godot-lib.3.6.stable.template_release.aar` |
| **Godot 4** | `com.winlator.runtime.godot4` | Godot 4.x (`.pck` major = 4) | Official `godot-lib.4.x.stable.template_release.aar` |

> **Optional Compatibility Fallback:** `winlator-vn` can check for our `com.winlator.runtime.*` packages first, and optionally fall back to already-installed `com.tyranor.runtime.renpy86` or JoiPlay packages (`cyou.joiplay.runtime.*`) if the user already has them installed.

---

## 3. Unified Launch Contract (`com.winlator.runtime.v1`)

All companion APKs implement one simple, versioned `Intent` contract.

### Intent Action & Flags
- **Action:** `com.winlator.runtime.action.LAUNCH`
- **Category:** `android.intent.category.DEFAULT`
- **Target:** explicit `.setPackage(packageName)`
- **Flags:** `Intent.FLAG_ACTIVITY_NEW_TASK`

### Intent Extras
| Extra Key | Type | Description |
|---|---|---|
| `com.winlator.runtime.extra.PROTOCOL_VERSION` | `int` | `1` |
| `com.winlator.runtime.extra.FOLDER_PATH` | `String` | Absolute canonical path to game root folder (e.g. `/storage/emulated/0/Games/MyVN`) |
| `com.winlator.runtime.extra.ENTRY_FILE` | `String` | Relative launch target (e.g. `game.pck` for Godot; empty `""` for Ren'Py) |
| `com.winlator.runtime.extra.GAME_TITLE` | `String` | Display title for task switcher / loading screen |
| `com.winlator.runtime.extra.ORIENTATION` | `int` | `ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE` (`0`) or `SCREEN_ORIENTATION_SENSOR_LANDSCAPE` (`6`) |
| `com.winlator.runtime.extra.SETTINGS` | `String` | JSON string (`{"version": 1, "values": { ... }}`) |

### Storage Permission Handling (Android 11+)
Each companion APK declares `MANAGE_EXTERNAL_STORAGE` (and `READ/WRITE_EXTERNAL_STORAGE` for API <= 29).
- When launched via `Intent` (or opened from launcher icon), if `Environment.isExternalStorageManager()` is `false`:
  1. Show a concise explanation dialog with a **Grant Storage Access** button.
  2. Open `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` for the companion package.
  3. On return (`onResume`), automatically continue launching the pending game.

---

## 4. Part A — Building Our Own Ren'Py Companion APKs

### How It Works (Zero C/C++ Compilation)
Official Ren'Py releases already ship everything compiled for Android `arm64-v8a`:
1. **`renpy-<ver>-rapt.zip`**:
   - `prototype/renpyandroid/src/main/jniLibs/arm64-v8a/librenpython.so` (Python + SDL2/SDL3 + Ren'Py Cython extensions)
   - `prototype/renpyandroid/src/main/java/org/renpy/android/...` (`PythonSDLActivity`, `AssetExtract`, etc.)
2. **`renpy-<ver>-sdk.tar.bz2`**:
   - `renpy/` (Python engine & `renpy/common/`)
   - Python stdlib (bundled inside RAPT's `private.mp3` / assets)

### Key Modifications in Our Wrapper
1. **External Game Path Loading:**
   - Read `FOLDER_PATH` from the incoming `Intent` instead of unpacking a bundled game from APK assets.
   - Extract only the shared `renpy/` engine + Python stdlib once into the companion app's `filesDir` (keyed by runtime `versionCode` so updates refresh automatically).
   - Point Ren'Py's `main.py` / `android_init` to `FOLDER_PATH` as `gamedir`.
2. **PC-Compatible Save Directory:**
   - Set `config.savedir` to `<FOLDER_PATH>/saves` (matching desktop Ren'Py, so PC and Android saves are directly portable).
3. **Settings Injection (`EXTRA_SETTINGS`):**
   Pass JSON settings into a small bootstrap script loaded before the game's `game/` scripts:
   - `hw_video`: `"auto"` | `"on"` | `"off"` (hardware video decoding)
   - `autosave`: `"auto"` | `"on"` | `"off"`
   - `phone_small_variant`: `boolean` (enable/disable Ren'Py's `small` phone UI variant)
   - `vsync`: `boolean`
   - `less_memory`: `boolean` (reduces texture/image cache for low-RAM devices)
   - `less_updates`: `boolean`
   - `dont_use_gl2`: `boolean` (Ren'Py 7.7 / 8.5 only; forces legacy GL renderer)
   - `recompile`: `boolean` (ignore stale `.rpyc` and recompile `.rpy` when present)
4. **Controls & Navigation:**
   - **Back button** maps to Ren'Py rollback / menu (does not abruptly kill the game).
   - Optional floating quick-bar (Menu, Skip, Auto, Hide UI, History, Rollback, Quick Save, Quick Load, Exit) with toggleable visibility.
   - Optional gamepad/keyboard pass-through.

---

## 5. Part B — Building Our Own Godot Companion APKs

### How It Works (Zero C/C++ Compilation)
Official Godot GitHub releases publish **`godot-lib.<version>.template_release.aar`**, which contains `libgodot_android.so` (arm64-v8a) and `org.godotengine.godot.GodotActivity`.

### Key Modifications in Our Wrapper
1. **Minimal `GodotRuntimeActivity extends GodotActivity`:**
   - Override `getCommandLine()` to return dynamic CLI arguments built from our `Intent`:
     - `--main-pack`, `<FOLDER_PATH>/<ENTRY_FILE>` (absolute path to `.pck`)
     - (Godot 4, when `compatibility_renderer = true`): `--rendering-method`, `gl_compatibility`
     - (Optional): `--user-data-dir` / redirect `user://` saves into `<FOLDER_PATH>/saves` (or companion app data if the game assumes writable `user://`).
2. **Embedded `.pck` Support (Windows Single-File `.exe`):**
   - Many Windows Godot games embed the `.pck` at the end of `Game.exe` (trailing `GDPC` magic + uint64 LE pack offset/size).
   - Note: Godot's `--main-pack` can read a `.pck` directly; if `--main-pack <Game.exe>` fails on Android, our launcher/runtime can extract the embedded `.pck` slice once into `<FOLDER_PATH>/.winlator_extracted.pck` (or cache dir) and pass that to `--main-pack`.
3. **Settings (`EXTRA_SETTINGS`):**
   - `rendering_method`: `"auto"` | `"gl_compatibility"` | `"mobile"` (Godot 4 only; default `gl_compatibility` for maximum Adreno/Mali compatibility)
   - `show_gamepad`: `boolean` (overlay virtual gamepad for controller-only Godot games)
   - `diagonal_movement`: `boolean` (8-way D-pad)
   - `haptic_feedback`: `boolean`
4. **Known Godot Limitations (Communicated in UI):**
   - **C# / .NET** Godot exports will not run on standard GDScript Android templates.
   - Games relying on Windows-only **GDNative / GDExtension `.dll`** plugins cannot load those DLLs on Android.
   - **Godot 4 minor versions:** if a game targets e.g. Godot 4.1 vs 4.4 and fails to load, we can either ship a second Godot 4.x APK or note the exact `.pck` engine version (`major.minor.patch`) in the game card/info dialog.

---

## 6. Part C — Integration into `winlator-vn`

Keep the integration consistent with `html5/`, `mkxp/`, and `krkr2/` inside **Native Games** (`Html5GamesFragment`).

### New Package: `app/src/main/java/com/winlator/runtime/`
1. **`ExternalEngineType.java`** (enum):
   - `RENPY_7` ("Ren'Py 7"), `RENPY_85` ("Ren'Py 8.5"), `RENPY_86` ("Ren'Py 8.6")
   - `GODOT_3` ("Godot 3"), `GODOT_4` ("Godot 4")
   - Each entry defines: primary `packageName` (`com.winlator.runtime.*`), `minVersionCode`, download URL (GitHub Releases), and optional fallback package/protocol.
2. **`ExternalRuntimeGame.java`**:
   - Model persisted as JSON under `filesDir/external_games/<id>.json`.
   - Fields: `id`, `name`, `gameDir`, `entryFile`, `engineType`, `detectedVersion` (e.g. `"8.5.3"` or `"4.2.1"`), `runtimeOverride` (optional user override), `settingsJson`.
   - Cover & icon loading uses **`NativeCoverArt`** (exact same priority: Custom Cover → `Cover.*` in game folder → EXE icon via `PEParser` → `icon_gamepad.png`).
3. **`RenPyGameScanner.java`**:
   - Detects a folder as Ren'Py if it contains:
     - `game/` directory with `.rpa`, `.rpy`, or `.rpyc` files (e.g. `game/script.rpy`, `game/options.rpy`), OR
     - `renpy/` directory alongside `game/`.
   - Version detection:
     1. Parse `game/script_version.txt` or `game/script_version.rpy` → `major.minor.patch`:
        - `< 8.0.0` → `RENPY_7`
        - `8.0.0 – 8.5.x` → `RENPY_85`
        - `>= 8.6.0` → `RENPY_86`
     2. Fallback: `lib/pythonlib2.7` exists → `RENPY_7`, else `RENPY_85`.
   - Avoids scanning inside `game/`, `renpy/`, `lib/` subdirectories once matched.
4. **`GodotGameScanner.java`**:
   - Scans folder for `.pck` files (case-insensitive `.pck`), reads first 20 bytes (little-endian):
     - Offset `0`: magic `0x43504447` (`"GDPC"`)
     - Offset `4`: pack format version
     - Offset `8`: engine `major` (`3` → `GODOT_3`, `4` → `GODOT_4`)
     - Offset `12`: engine `minor`
     - Offset `16`: engine `patch`
   - Optional secondary check: if no standalone `.pck`, check `.exe` trailer (last 4 bytes == `"GDPC"`, preceding 8 bytes == pack size) to detect single-file Windows Godot `.exe` games.
5. **`ExternalRuntimeLauncher.java`**:
   - Checks `PackageManager.getPackageInfo(pkg, 0)` and `longVersionCode >= minVersionCode`.
   - If not installed or outdated: shows an `AlertDialog` with the required runtime name, detected game version, and a **Download APK** button opening the GitHub Releases URL.
   - If installed: builds the `com.winlator.runtime.action.LAUNCH` Intent and calls `startActivity(intent)`.
6. **`Html5GamesFragment.java` & UI Updates**:
   - Add `ExternalRuntimeGame` items to the unified Native Games grid/list and canonical-path duplicate filter (`isGameDirAlreadyAdded`).
   - Add **Ren'Py** and **Godot** scanners to `scanFolderForGames()`.
   - Add a **Runtime Modules** item to the 3-dot toolbar menu showing install status + version + download link for each companion APK.
   - Add per-game **Settings** dialog (runtime version override + engine-specific toggles).
   - Add `<queries>` entries in `app/src/main/AndroidManifest.xml` for `com.winlator.runtime.*` (and any optional fallback packages) so Android 11+ package visibility allows `getPackageInfo()` to see them.

---

## 7. Build & Repository Structure

Create a separate companion repository (e.g. `winlator-vn-runtimes`) or top-level Gradle workspace so building `winlator-vn` stays fast:

```text
winlator-vn-runtimes/
├── settings.gradle
├── runtime-common/          # Shared Intent contract, storage permission dialog, overlay UI
├── renpy-base/              # Shared Ren'Py external-folder bootstrap & settings loader
├── renpy7-app/              # Assembles renpy-7.7.1-rapt + sdk -> com.winlator.runtime.renpy7
├── renpy85-app/             # Assembles renpy-8.5.3-rapt + sdk -> com.winlator.runtime.renpy85
├── renpy86-app/             # Assembles renpy-8.6.x-rapt + sdk -> com.winlator.runtime.renpy86
├── godot-base/              # Shared GodotActivity wrapper & virtual gamepad overlay
├── godot3-app/              # Wraps godot-lib.3.6.aar -> com.winlator.runtime.godot3
├── godot4-app/              # Wraps godot-lib.4.x.aar -> com.winlator.runtime.godot4
└── scripts/
    └── fetch_upstreams.py   # Downloads & verifies official Ren'Py RAPT/SDK & Godot AARs
```

Each `*-app` module builds an independent signed release APK (`arm64-v8a`) that can be published on GitHub Releases and downloaded directly from `winlator-vn`'s **Runtime Modules** menu.

---

## 8. Phased Implementation Roadmap

### Phase 1 — `winlator-vn` Client Foundation
- Add `<queries>` to `AndroidManifest.xml`.
- Implement `ExternalEngineType`, `ExternalRuntimeGame`, `RenPyGameScanner`, `GodotGameScanner`, `ExternalRuntimeLauncher`.
- Integrate into `Html5GamesFragment` (scanning, cards/list, duplicate check, Runtime Modules status dialog, per-game settings).
- *(Optional)* Enable fallback to existing `com.tyranor.runtime.renpy86` / JoiPlay APKs so scanning & launching can be tested immediately before building our own APKs.

### Phase 2 — First Companion APK: `com.winlator.runtime.godot4` & `godot3`
- Smallest and fastest to bring up (1 Activity subclass + `godot-lib.aar` + storage permission check).
- Verify standalone `.pck` launch, `gl_compatibility` renderer toggle, and embedded-`.exe` `.pck` extraction.

### Phase 3 — Ren'Py Companion APKs: `renpy86`, `renpy85`, `renpy7`
- Set up `fetch_upstreams.py` to pull official RAPT + SDK archives.
- Implement `runtime-common` + `renpy-base` external `gamedir` & `<gameFolder>/saves` redirection + settings injection.
- Build and test `renpy86` (SDL3), `renpy85` (SDL2), and `renpy7` (Python 2.7) against real games.

### Phase 4 — Polish
- Add floating VN quick-bar for Ren'Py and optional virtual gamepad overlay for Godot.
- Publish signed companion APKs to GitHub Releases and wire direct download URLs into `ExternalEngineType`.
