# HOI4 lightweight launcher / mod manager

This is the native Win32 mod launcher used with the Android wrapper. It can
also run on a normal Windows PC; it does not include or download the game.

## Files

- `hoi4launcher.c` — source (MIT licensed).
- `hoi4launcher.exe` — current Windows/Wine build.
- `wqy-microhei.ttc` — bundled Chinese UI font (see `licenses/WQY-MicroHei-copyright.txt`).
- `launcher.ini.example` — PC configuration template.

## PC usage

1. Copy `hoi4launcher.exe` and `wqy-microhei.ttc` into a writable folder.
2. Copy `launcher.ini.example` to `launcher.ini` beside the exe.
3. Set `GameDir=` to your Hearts of Iron IV folder, for example:

   ```ini
   GameDir=C:\Program Files (x86)\Steam\steamapps\common\Hearts of Iron IV
   ```

4. Run `hoi4launcher.exe`. The launcher reads the local MOD folder under
   `Documents\Paradox Interactive\Hearts of Iron IV\mod` and starts `hoi4.exe`
   for the selected profile.

Without a `launcher.ini`, the current launcher only searches a few common
paths (`C:\HOI4`, `C:\game`, etc.); Steam's default library path is not
detected automatically yet. If the game is not found, set `GameDir` as above.

The low-memory mode is on by default in the current build. It can be toggled
from the launcher settings; the PC example sets `LowMemory=0`.

Settings → Performance & DLC also contains:

- **DLC master switch**: disables or re-enables all DLCs that have a `.dlc`
  metadata file under the game's `dlc/` directory by rewriting
  `dlc_load.json`. Integrated DLCs without such metadata cannot be controlled
  this way. A game restart is required after switching.
- **Ultra-low profile**: disables every map draw option except rivers and
  weather, keeps resolution, GUI scale and texture quality unchanged, and sets
  a 45 FPS cap through the DXVK configuration. The map becomes almost entirely
  black, so this mode is only meant for testing or emergency performance.
  Turning it off restores the settings from before it was enabled.

## Build

```bash
x86_64-w64-mingw32-gcc -O2 -Wall -Wextra -municode -mwindows \
  -DUNICODE -D_UNICODE -o hoi4launcher.exe hoi4launcher.c \
  -lgdi32 -luser32 -lshlwapi -lole32 -luuid -lcomdlg32 -lshell32 -ladvapi32
```

The executable imports only standard Windows DLLs. It manages local mods,
switches MOD profiles, edits the game's language/interface settings, and starts
the game. It does not contact Steam or the network.
