# WinLutus 1.0

WinLutus is the first release under its own name. It runs Windows games and programs on Android with Wine and Box64, and runs many visual novel and RPG engines directly, without Wine.

It is based on winlator-zmod (from the original Winlator). Its package name is `com.winlutus`, so it installs next to Winlator without replacing it. Containers and settings are not shared between the two apps.

> Use at your own risk. This app comes with no warranty.

## Highlights

- **Built-in Wine 11.6** with many game fixes, shipped separately from the rootfs so it can be updated on its own.
- **Games tab:** Wine shortcuts and native games in one list with cover art.
- **Native games** without Wine: HTML5 (RPG Maker MV/MZ, NW.js, TyranoScript, Electron, Construct, Cocos), RPG Maker XP/VX/VX Ace, KiriKiri2, Flash and, through companion apps, Ren'Py and Godot.
- **File Manager tab:** browse phone storage, SD cards, USB drives and SMB network shares, with 7-Zip archives, a text editor and an image viewer.
- **Translator:** on-screen OCR translation for Japanese games, with online or offline models.
- **New defaults:** Turnip 26.3.1, DXVK 3.2, Box64 0.4.6 and PulseAudio audio.

## Windows games

**Wine**
- Wine 11.6 is the built-in version. The older built-in versions are available as `.wcp` packages.
- The built-in Wine updates by itself when the app ships a new one. About shows the app build and the Wine build.
- New containers get Wine Gecko and Mono without downloading them, and all containers share one copy.
- Fixes include:
  - no crash when a game switches to fullscreen without giving a resolution;
  - black (not white) borders around scaled fullscreen games;
  - faster file lookups on external storage;
  - ALSA and PulseAudio audio fixes, including recovery after a Bluetooth route change;
  - d2d1 blending;
  - Electron/GPU window placement;
  - DirectDraw and 16-bit program fixes.

**Graphics and emulation**
- Turnip 26.3.1 and DXVK 3.2 (also 3.2-gplasync) are the defaults.
- Zink + WGL is the default OpenGL setup on Adreno. Freedreno (KGSL) is available as an option.
- DirectDraw: CNC DDraw is the default wrapper with DXVK, and WineD3D is used for DirectDraw.
- Box64 0.4.6, with a signal-handling fix, is the default. It has a Unity preset and Unity detection; the RPG Maker preset is removed. The default preset is Intermediate.
- X server fixes for frame presentation, DRI3 buffers, stretched windows, pointer input and Mesa's client-side GLX.

**Discs and old games**
- Virtual CD/DVD drive with CD audio. Supported images: bin/cue, img/ccd, mdf/mds (including MDS v2), cdi, ISO and UDF (DVD).
- 256-color and high-color (16-bit) modes for old programs (`run8.exe`, `run16.exe`).
- otvdm for 16-bit Windows programs, with ShellExecute fixes and Notepad.
- Drives on SD cards and USB storage are marked as removable for Wine.

**Containers and shortcuts**
- Export and import of complete container and shortcut settings.
- Each shortcut keeps a snapshot of its container settings.
- Auto screen size for shortcuts, plus a resolution menu to change the desktop size while a game runs.
- Shortcuts can target any `.exe` or `.bat` in the game folder.
- Windows component packages: install a package (for example a .NET or Visual C++ runtime you packed yourself) from Contents, then tick it in a container to apply it. No packages are included.
- Rootfs patches (WFM, mpv, image viewer) are updated in each container when the app has new ones.
- PulseAudio is the default audio driver for new containers.
- DirectSound and DirectMusic default to builtin. DirectMusic uses the soundfont you select. FluidSynth is updated to 2.6.3.

**In-game side panel**
- A new icon rail replaces the navigation drawer. It holds Screen (fullscreen, magnifier, picture in picture), Controls, Translator, Task Manager and Active Windows.
- A compact Performance HUD shows FPS, CPU, temperature, power, RAM and GPU name, with adjustable text size.
- Task Manager shows the real program icons.

**Bundled programs inside Wine:** WFM file manager, 7-Zip, mpv (video), Minimal Image Viewer, AkelPad, rclone (network drives).

## Native games (no Wine)

- **HTML5:**
  - RPG Maker MV/MZ, NW.js (packed and plain), TyranoScript, Electron, Construct 2, Cocos Creator and plain web pages;
  - games packed in `.zip` files;
  - fullscreen, a Reset option and on-screen gamepad;
  - fixes for touch, media and memory use.
- **RPG Maker XP/VX/VX Ace** with mkxp-z:
  - Japanese/Chinese/Korean fonts;
  - the RTP is detected automatically from `WinLutus/RTP`;
  - better Win32API compatibility.
- **KiriKiri2:**
  - Shift-JIS text and json.dll/dt.dll compatibility;
  - a patch downloader;
  - touch mouse cursor and faster rendering;
  - Flash movies through Ruffle.
- **Flash:** `.swf` files and Flash Projector `.exe` games through Ruffle.
- **Ren'Py and Godot:** played through separate runtime apps that WinLutus starts.
- Games packed with Enigma Virtual Box are unpacked automatically when added.

**Games tab**
- Wine shortcuts and native games together in one card list with cover art, engine badges and container/Wine version labels.
- Scan a folder for Wine or native games.
- Filter by engine, and show or hide missing games.

## Controls

- Shared on-screen controls for all native games, with a profile editor (D-pad separation, stick dead zones, 4-way mode).
- An in-game editor for Wine virtual controls: long-press to add, tap to edit, with Undo/Cancel/Save. All Wine control types are supported (radial menu, range button, MIDI key, mouse move mode).
- Redesigned Input Controls screen. Preferred Input API and Game Controllers now live there.
- Better keyboard and controller detection, D-pad fixes, and shifted symbols typed from the on-screen keyboard.

## File Manager tab

- Browse internal storage, SD cards and USB drives.
- SMB network shares: copy or move in both directions, extract remote archives, and see a transfer dialog with speed and progress that can run in the background.
- 7-Zip extraction and compression.
- Side panel with home, storages (with usage), servers, bookmarks (drag to reorder) and recent folders.
- Thumbnails, image viewer, text editor and APK install.
- Recursive Find File with history.
- Run an `.exe` in a container or make a shortcut for it.
- Remembers your place: going back or up returns to the folder you came from. The WFM file manager inside Wine does the same.

## Translator

- Screen OCR for Japanese (Meiki OCR) and other languages (ML Kit).
- Translation online, or offline with downloadable models (HY-MT2 1.8B, Qwen 3.5 2B, Gemma 4 E2B).
- Live mode follows the game's text, keeps choices and speaker names apart, and avoids flicker.
- Custom per-game prompts and a shared word-replacement list.
- Optional recording to `WinLutus/translation/<game>.txt`.
- Can be bound to a controller or on-screen button (Action: Translate).

## Storage

App files live in `WinLutus/` on shared storage: logs, exported profiles, controls, RTP, translations, and WFM bookmarks and network servers.

## Credits

See the README for the full list of projects WinLutus builds on and the licenses of the bundled programs.
