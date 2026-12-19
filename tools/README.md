# Build helper scripts

These scripts were used while building the Android wrapper. They are provided for
provenance and reproducibility, but they are **not** ready-to-run portable tools:

- They contain local development paths such as `/root/hoi4/...`.
- They expect a legally acquired, user-supplied game archive.
- They must never be pointed at this Git repository's contents as game data.

Files:

- `make_game_zips.py` — splits a user-supplied game archive into `hoi4_base.zip`
  and `HOI4_DLC_Pack.zip` without recompressing payloads.
- `add_apk_assets.py` — appends the base chunks to a small unsigned APK and
  updates the ZIP central directory; sign the result separately.
- `extract_game.py` — development helper for extracting the source archive.

No game files, DLC, APKs or base chunks are stored in this repository.
