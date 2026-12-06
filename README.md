<p align="center">
	<img src="logo.png" width="376" height="128" alt="WinLutus Logo" />
</p>

# WinLutus

WinLutus runs Windows games and programs on Android with Wine and Box64. It also runs many visual novel and RPG engines directly, without Wine.

It is based on [winlator-zmod](https://github.com/moze30/winlator-zmod), which comes from the original [Winlator](https://github.com/brunodev85/winlator). WinLutus uses its own package name (`com.winlutus`), so it installs next to Winlator without replacing it. Each app keeps its own containers and settings.

> **Use at your own risk.** This app comes with no warranty. It is fully open source, so you can modify it for your own needs.
>
> Most of the code was written with AI help (Claude Code, Opus 5.5) and reviewed by me. I am not a professional developer, just an enthusiast adding what I want to Winlator.

## Features

**Windows games**
- External storage support (SD card, USB HDD/SSD)
- Export and import of container and shortcut settings
- External mouse and keyboard input by default
- Virtual CD/DVD drive with CD audio
- Disc image formats: bin/cue, img/ccd, mdf/mds, cdi, ISO (ISO 9660) and UDF (DVD)

**Native games** (run without Wine)
- HTML5 games in a WebView: RPG Maker MV/MZ, NW.js, TyranoScript, Electron and web pages
- RPG Maker XP, VX and VX Ace (mkxp-z)
- KiriKiri2
- Ren'Py and Godot, through separate runtime apps that WinLutus starts
- Shared on-screen controls for all native games, with a profile editor (D-pad and stick dead zones, button spacing)

## Bundled programs

These programs are separate works, shipped next to WinLutus ("mere aggregation" in GPL terms) and started as separate processes. Each keeps its own license, and they are redistributed unmodified.

| Component | Location | License | Link |
|---|---|---|---|
| otvdm / winevdm (otya128), includes Wine code | `opt/apps/otvdm` | GPL-2.0 (Wine parts LGPL-2.1-or-later) | https://github.com/otya128/winevdm |
| 7-Zip (Igor Pavlov) | `opt/apps/7-Zip` | GNU LGPL-2.1-or-later, BSD-3-Clause parts, unRAR restriction | https://www.7-zip.org/license.txt |
| mpv (mpv contributors), includes FFmpeg | `opt/apps/mpv` (from `mpv.tzst`) | GPL-2.0-or-later | https://mpv.io/ |
| Minimal Image Viewer v2.0.6 (deminimis) | `opt/apps/MinimalImageViewer` (from `imageviewer.tzst`) | GPL-3.0 | https://github.com/deminimis/minimalimageviewer |
| AkelPad | `opt/apps/AkelPad.exe`, `opt/apps/AkelFiles` | BSD | https://akelpad.sourceforge.net/ |
| cnc-ddraw (FunkyFr3sh) | `opt/apps/d7d8tod9/cncddraw.7z`, `ra2.7z` | MIT | https://github.com/FunkyFr3sh/cnc-ddraw |
| libretro glsl-shaders (in cnc-ddraw `Shaders`) | `opt/apps/d7d8tod9/cncddraw.7z`, `ra2.7z` | per shader, see the shader headers | https://github.com/libretro/glsl-shaders |
| CnCNet `wsock32.dll` (Toni Spets) | `opt/apps/d7d8tod9/ra2.7z` | see the CnCNet project | https://github.com/CnCNet |
| dxwrapper (Elisha Riedlinger), includes DDrawCompat and zlib | `opt/apps/d7d8tod9/dxwrapper.7z` | zlib | https://github.com/elishacloud/dxwrapper |
| dgVoodoo 2 v2.81.3 (Dege) | `opt/apps/d7d8tod9/dgvoodoo.7z` | freeware, © 2013-2023 Dege | http://dege.freeweb.hu/ |
| Mesa `opengl32.dll` (Gallium WGL) | `opt/apps/d7d8tod9/opengl32.7z` | MIT | https://www.mesa3d.org/ |
| Mozilla CA certificate bundle (`cacert.pem`, from curl) | `etc/ca-certificates` | MPL-2.0 | https://curl.se/docs/caextract.html |
| DMZ cursor theme | `usr/share/icons/dmz` | CC-BY-SA-3.0 | https://packages.debian.org/sid/dmz-cursor-theme |

When redistributing, keep each component's license file next to it. For the GPL/LGPL components (otvdm, 7-Zip, mpv, Minimal Image Viewer), the source of the shipped version is available at the links above.

## Acknowledgements

Credits for components used in this project:

- Original Winlator ([brunodev85](https://github.com/brunodev85/winlator))
- winlator-zmod ([moze30](https://github.com/moze30/winlator-zmod))
- Wine ([WineHQ](https://www.winehq.org/))
- Box64/Box32/Box86 ([ptitSeb](https://github.com/ptitSeb))
- Box64 fix ([Pipetto-crypto](https://github.com/Pipetto-crypto/box64))
- FEX ([FEX-Emu](https://github.com/FEX-Emu))
- Mesa: Turnip, Zink, VirGL ([mesa3d.org](https://www.mesa3d.org))
- Nightly Turnip ([The412Banner](https://github.com/The412Banner/Banners-Turnip))
- turnip_mrpurple_T29 ([MrPurple666](https://github.com/MrPurple666/purple-turnip/releases))
- DXVK ([doitsujin](https://github.com/doitsujin/dxvk))
- VKD3D ([WineHQ](https://gitlab.winehq.org/wine/vkd3d))
- GPLAsync patch ([Ph42oN](https://gitlab.com/Ph42oN))
- Sarek ([pythonlover02](https://github.com/pythonlover02))
- Nightly component builds ([Xnick417x](https://github.com/Xnick417x/winlator-nightly-wcp))
- Pre Regression ([Arihany](https://github.com/Arihany/WinlatorWCPHub))
- glibc patches ([Termux Pacman](https://github.com/termux-pacman/glibc-packages))
- cnc-ddraw ([FunkyFr3sh](https://github.com/FunkyFr3sh/cnc-ddraw))
- mkxp-z ([mkxp-z](https://github.com/mkxp-z/mkxp-z))
- KiriKiri2 ([krkr2](https://github.com/2468785842/krkr2))
- Ruffle ([ruffle.rs](https://ruffle.rs))
- Ren'Py ([renpy.org](https://www.renpy.org))
- Godot ([godotengine.org](https://godotengine.org))
- Search icon ([Flaticon](https://www.flaticon.com/free-icons/search))

Special thanks to all the developers involved in these projects.
