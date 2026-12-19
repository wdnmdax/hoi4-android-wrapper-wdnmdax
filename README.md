# HOI4 Android Wrapper — unofficial source

Source-only project for running a **legally owned copy** of *Hearts of Iron IV* 1.20.2 on Android through a Winlator fork, plus a lightweight Windows mod launcher.

> **This repository contains no game files.** No APK, DLC data, `integrated_dlc`, base archive/chunks, savegames, mods, or signing keys are included. You must provide your own legally acquired game files and build/pack them yourself.

## Repository layout

- `android/` — Winlator Android app source with the HOI4 integration:
  - embedded-base setup and first-launch extraction;
  - DLC pack import;
  - transactional MOD import with progress, preflight validation, automatic rollback and cleanup after an interrupted import;
  - launcher integration;
  - diagnostic log export.
- `launcher/` — lightweight native Win32 mod manager/launcher:
  - `hoi4launcher.c`, prebuilt `hoi4launcher.exe`, bundled Chinese font, example config.
- `tools/` — helper scripts used to build the base/DLC archives and to append base chunks to an APK. These are development tools and contain local paths; read `tools/README.md` before running them.
- `licenses/` — third-party font license texts.

## Licenses

This is a mixed-license repository:

- `android/`: Winlator fork, **LGPL-2.1** — see `LICENSE` and `android/LICENSE`.
- `launcher/`: **MIT** — see `LICENSE-MIT` and the SPDX header in `hoi4launcher.c`.
- WenQuanYi Micro Hei font: Apache-2.0 or GPL-3+ with font exception — see `licenses/WQY-MicroHei-copyright.txt`.
- *Hearts of Iron IV*, its DLCs and related marks belong to Paradox Interactive. They are **not** part of this repository.

## Build

### Android

```bash
cd android
# Set sdk.dir in android/local.properties for your machine.
./gradlew assembleRelease
```

The build requires a JDK 17 and Android SDK. The `android/` directory is the Winlator app source plus the HOI4 changes; the game archive/chunks and DLC pack are intentionally absent. Use `tools/README.md` if you want to build your own game pack from files you own. Do not put game files into Git.

### Windows mod manager

With `x86_64-w64-mingw32-gcc` available:

```bash
cd launcher
x86_64-w64-mingw32-gcc -O2 -Wall -Wextra -municode -mwindows \
  -DUNICODE -D_UNICODE -o hoi4launcher.exe hoi4launcher.c \
  -lgdi32 -luser32 -lshlwapi -lole32 -luuid -lcomdlg32 -lshell32 -ladvapi32
```

The launcher needs `wqy-microhei.ttc` beside the executable. See `launcher/README.md` for the current PC path-detection limitation and `launcher.ini` setup.

## Current status / known limitations

- Stock Winlator does not run HOI4 out of the box; this fork adds the HOI4-specific setup, memory settings, touch controls and packaging workflows.
- The prebuilt launcher is the current Windows/Wine build. On a normal PC it can run, but automatic Steam game-directory detection is not implemented yet; set `GameDir` in `launcher.ini` (see the example) if the game is not in a default path.
- The launcher's low-memory profile was added for 12GB Android devices; on PC it can be toggled in the launcher settings. Settings → Performance & DLC also provides a bulk DLC enable/disable switch and an ultra-low profile (all map draw options except rivers/weather disabled, DXVK frame cap set to 45, resolution/GUI/texture quality unchanged).
- This repository is source-only. No APK is provided because the APK must contain the game data, which cannot be redistributed here.

## Credits

- Winlator by Bruno André / contributors: https://github.com/brunodev85/winlator
- Wine, Box64, Mesa/Turnip, DXVK, VKD3D and the other projects listed in `android/README.md`.
- The HOI4 launcher and Android integration code in this repository were written for this project.

## Unofficial / legal

This project is not affiliated with, sponsored by, or endorsed by Paradox Interactive or the Winlator project. You are responsible for complying with all applicable licenses and with the game's EULA, and for ensuring you have the right to use and modify your own game files.
