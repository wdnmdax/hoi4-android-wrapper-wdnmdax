#!/usr/bin/env python3
"""Append stored asset chunks to an unsigned APK and update its ZIP central directory.

Why not let Gradle package the 3 GB of assets?  The Java heap in this build
environment cannot hold them during compressReleaseAssets.  The APK is small
without the game chunks; this script adds the already-compressed chunks as
uncompressed ZIP entries after the existing entries and before the central
directory, then apksigner re-signs the result.
"""
import os
import shutil
import struct
import sys
import zlib

APK = "/root/hoi4/winlator-src/winlator-app-a030f552f452158a2db64fdb32b490fa19c0b48d/app/build/outputs/apk/release/app-release-unsigned.apk"
CHUNK_DIR = "/root/hoi4/final/base_chunks"
OUT = "/root/hoi4/final/HOI4-Winlator-11.3-HOI4.5-unsigned-full.apk"
ASSET_PREFIX = "assets/hoi4_base/"


def find_eocd(f):
    f.seek(0, os.SEEK_END)
    size = f.tell()
    read = min(size, 65557)
    f.seek(size - read)
    data = f.read(read)
    idx = data.rfind(b"PK\x05\x06")
    if idx < 0:
        raise RuntimeError("EOCD not found")
    eocd_abs = size - read + idx
    f.seek(eocd_abs)
    eocd = f.read(22)
    (sig, disk, cd_disk, n_disk, n_total, cd_size, cd_offset, comment_len) = struct.unpack(
        "<IHHHHIIH", eocd)
    if sig != 0x06054B50:
        raise RuntimeError("bad EOCD")
    if disk or cd_disk or n_disk != n_total:
        raise RuntimeError("multi-disk ZIP unsupported")
    if n_total == 0xFFFF or cd_offset == 0xFFFFFFFF or cd_size == 0xFFFFFFFF:
        raise RuntimeError("ZIP64 APK unsupported by this build script")
    if comment_len:
        raise RuntimeError("unexpected ZIP comment")
    return cd_offset, cd_size, n_total, size


def crc_file(path):
    crc = 0
    with open(path, "rb") as f:
        while True:
            block = f.read(1 << 20)
            if not block:
                break
            crc = zlib.crc32(block, crc)
    return crc & 0xFFFFFFFF


def main():
    chunks = sorted(
        os.path.join(CHUNK_DIR, name)
        for name in os.listdir(CHUNK_DIR)
        if name.endswith(".part")
    )
    if not chunks:
        raise SystemExit("no chunk files")

    with open(APK, "rb") as f:
        cd_offset, cd_size, old_count, old_size = find_eocd(f)
        print("old apk", old_size, "cd_offset", cd_offset, "cd_size", cd_size, "entries", old_count)
        f.seek(0)
        prefix = f.read(cd_offset)
        f.seek(cd_offset)
        old_cd = f.read(cd_size)

    with open(OUT, "wb") as out:
        out.write(prefix)
        new_local_size = 0
        central = bytearray()
        for path in chunks:
            name = ASSET_PREFIX + os.path.basename(path)
            size = os.path.getsize(path)
            crc = crc_file(path)
            # Local header: 30 bytes, method 0 (stored).
            # Pad the local extra field so the asset payload starts at a 4-byte boundary.
            base = out.tell()
            name_bytes = name.encode("utf-8")
            extra_len = (4 - ((base + 30 + len(name_bytes)) % 4)) % 4
            local = struct.pack(
                "<IHHHHHIIIHH",
                0x04034B50, 20, 0, 0, 0, 0,
                crc, size, size, len(name_bytes), extra_len
            )
            offset = base
            out.write(local)
            out.write(name_bytes)
            if extra_len:
                out.write(b"\x00" * extra_len)
            with open(path, "rb") as src:
                shutil.copyfileobj(src, out, 1 << 20)
            new_local_size += 30 + len(name_bytes) + extra_len + size
            central += struct.pack(
                "<IHHHHHHIIIHHHHHII",
                0x02014B50, 20, 20, 0, 0, 0, 0, crc, size, size,
                len(name_bytes), 0, 0, 0, 0, 0, offset
            )
            central += name_bytes
            print("added", name, size, "offset", offset, flush=True)

        new_cd_offset = out.tell()
        out.write(old_cd)
        out.write(central)
        new_cd_size = out.tell() - new_cd_offset
        new_count = old_count + len(chunks)
        if new_count > 0xFFFF:
            raise RuntimeError("too many ZIP entries")
        out.write(struct.pack(
            "<IHHHHIIH", 0x06054B50, 0, 0, new_count, new_count,
            new_cd_size, new_cd_offset, 0
        ))

    print("OUT", OUT, os.path.getsize(OUT), "cd_offset", new_cd_offset,
          "cd_size", new_cd_size, "entries", new_count)


if __name__ == "__main__":
    main()
