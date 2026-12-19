#!/usr/bin/env python3
"""Create the base-only game ZIP and the DLC data pack without recompressing data.

The original game archive is ZIP64 and about 7 GB.  We only need to copy the
central-directory metadata and the already-compressed file payloads.  Keeping the
payload bytes untouched is very fast and avoids allocating a lot of RAM.

Outputs (under /root/hoi4/final):
  hoi4_base.zip        - everything except Hearts of Iron IV/dlc/
  HOI4_DLC_Pack.zip    - only Hearts of Iron IV/dlc/, with the top-level path stripped
  base_meta.json
  dlc_meta.json
"""
import json
import os
import struct
import sys
import time
import zipfile
from datetime import datetime

SRC = "/sdcard/Download/www/Hearts of Iron IV(1.20.2).zip"
OUT_DIR = "/root/hoi4/final"
BASE_ZIP = os.path.join(OUT_DIR, "hoi4_base.zip")
DLC_ZIP = os.path.join(OUT_DIR, "HOI4_DLC_Pack.zip")
BASE_PREFIX = "Hearts of Iron IV/"
DLC_PREFIX = "Hearts of Iron IV/dlc/"


def dos_datetime(info):
    try:
        dt = datetime(*info.date_time)
        if dt.year < 1980:
            dt = datetime(1980, 1, 1)
        return dt
    except Exception:
        return datetime(1980, 1, 1)


def write_local_and_copy(f_in, f_out, info, out_name):
    """Return central-directory metadata for one copied entry."""
    f_in.seek(info.header_offset)
    hdr = f_in.read(30)
    if len(hdr) != 30 or hdr[:4] != b"PK\x03\x04":
        raise RuntimeError("bad local header at %d for %s" % (info.header_offset, info.filename))
    fnlen, extralen = struct.unpack_from("<HH", hdr, 26)
    data_offset = info.header_offset + 30 + fnlen + extralen
    compressed_size = info.compress_size
    if compressed_size > 0x7FFFFFFF:
        raise RuntimeError("entry too large for ZIP32: %s" % info.filename)

    dt = dos_datetime(info)
    mtime = (dt.hour << 11) | (dt.minute << 5) | (dt.second // 2)
    mdate = ((dt.year - 1980) << 9) | (dt.month << 5) | dt.day
    flags = (info.flag_bits & ~0x0008) & ~0x0001 & ~0x0002
    # Names in this archive are UTF-8; preserve that marker.
    flags |= 0x0800
    method = info.compress_type
    crc = info.CRC & 0xFFFFFFFF
    usize = info.file_size
    csize = compressed_size
    if usize > 0x7FFFFFFF:
        raise RuntimeError("uncompressed entry too large for ZIP32: %s" % info.filename)

    out_name_bytes = out_name.encode("utf-8")
    offset = f_out.tell()
    f_out.write(struct.pack(
        "<IHHHHHIIIHH",
        0x04034B50, 20, flags, method, mtime, mdate,
        crc, csize, usize, len(out_name_bytes), 0
    ))
    f_out.write(out_name_bytes)

    f_in.seek(data_offset)
    remaining = csize
    while remaining:
        chunk = f_in.read(min(1 << 20, remaining))
        if not chunk:
            raise RuntimeError("unexpected EOF copying %s" % info.filename)
        f_out.write(chunk)
        remaining -= len(chunk)

    central = struct.pack(
        "<IHHHHHHIIIHHHHHII",
        0x02014B50,
        info.create_version | (info.create_system << 8),
        20,
        flags,
        method,
        mtime,
        mdate,
        crc,
        csize,
        usize,
        len(out_name_bytes),
        0,
        0,
        0,
        info.internal_attr,
        info.external_attr,
        offset
    )
    return central + out_name_bytes


def add_directory(f_out, name):
    """Add an explicit directory entry (useful for K:\HOI4\...\dlc)."""
    name_bytes = name.encode("utf-8")
    # No compression, empty directory.
    flags = 0x0800
    dt = datetime.now()
    mtime = (dt.hour << 11) | (dt.minute << 5) | (dt.second // 2)
    mdate = ((dt.year - 1980) << 9) | (dt.month << 5) | dt.day
    offset = f_out.tell()
    f_out.write(struct.pack(
        "<IHHHHHIIIHH",
        0x04034B50, 20, flags, 0, mtime, mdate, 0, 0, 0,
        len(name_bytes), 0
    ))
    f_out.write(name_bytes)
    central = struct.pack(
        "<IHHHHHHIIIHHHHHII",
        0x02014B50, 0x0314, 20, flags, 0, mtime, mdate, 0, 0, 0,
        len(name_bytes), 0, 0, 0, 0, 0xED41, offset
    )
    return central + name_bytes


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    print("opening", SRC, flush=True)
    zf = zipfile.ZipFile(SRC)
    infos = zf.infolist()
    total = len(infos)
    print("entries", total, flush=True)

    base_cd = []
    dlc_cd = []
    base_files = 0
    dlc_files = 0
    base_raw = 0
    dlc_raw = 0
    t0 = time.time()

    with open(SRC, "rb") as f_in, open(BASE_ZIP, "wb") as f_base, open(DLC_ZIP, "wb") as f_dlc:
        # Make sure the optional DLC directory exists in the base installation.
        base_cd.append(add_directory(f_base, "Hearts of Iron IV/dlc/"))

        for idx, info in enumerate(infos):
            name = info.filename
            if info.is_dir() or name.endswith("/"):
                continue
            if name.startswith(DLC_PREFIX):
                out_name = name[len(BASE_PREFIX):]  # dlc/...
                dlc_cd.append(write_local_and_copy(f_in, f_dlc, info, out_name))
                dlc_files += 1
                dlc_raw += info.file_size
            elif name.startswith(BASE_PREFIX):
                base_cd.append(write_local_and_copy(f_in, f_base, info, name))
                base_files += 1
                base_raw += info.file_size
            else:
                # Nothing in this archive should be outside the top-level folder.
                print("skip outside top-level:", name, flush=True)

            if idx and idx % 2000 == 0:
                print("progress", idx, "/", total,
                      "base", round(f_base.tell() / 1e9, 3),
                      "dlc", round(f_dlc.tell() / 1e9, 3),
                      "elapsed", round(time.time() - t0, 1), flush=True)

        base_cd_offset = f_base.tell()
        f_base.write(b"".join(base_cd))
        base_cd_size = f_base.tell() - base_cd_offset
        base_count = len(base_cd)
        f_base.write(struct.pack(
            "<IHHHHIIH", 0x06054B50, 0, 0, base_count, base_count,
            base_cd_size, base_cd_offset, 0
        ))

        dlc_cd_offset = f_dlc.tell()
        f_dlc.write(b"".join(dlc_cd))
        dlc_cd_size = f_dlc.tell() - dlc_cd_offset
        dlc_count = len(dlc_cd)
        f_dlc.write(struct.pack(
            "<IHHHHIIH", 0x06054B50, 0, 0, dlc_count, dlc_count,
            dlc_cd_size, dlc_cd_offset, 0
        ))

    base_zip_size = os.path.getsize(BASE_ZIP)
    dlc_zip_size = os.path.getsize(DLC_ZIP)
    base_meta = {
        "archive_bytes": base_zip_size,
        "uncompressed_bytes": base_raw,
        "files": base_files,
        "source": "Hearts of Iron IV(1.20.2).zip minus dlc/",
    }
    dlc_meta = {
        "archive_bytes": dlc_zip_size,
        "uncompressed_bytes": dlc_raw,
        "files": dlc_files,
        "source": "Hearts of Iron IV(1.20.2).zip dlc/ only",
    }
    with open(os.path.join(OUT_DIR, "base_meta.json"), "w", encoding="utf-8") as f:
        json.dump(base_meta, f, ensure_ascii=False, indent=2)
    with open(os.path.join(OUT_DIR, "dlc_meta.json"), "w", encoding="utf-8") as f:
        json.dump(dlc_meta, f, ensure_ascii=False, indent=2)

    print("BASE", base_zip_size, base_files, base_raw, flush=True)
    print("DLC ", dlc_zip_size, dlc_files, dlc_raw, flush=True)
    print("done", round(time.time() - t0, 1), "seconds", flush=True)


if __name__ == "__main__":
    main()
