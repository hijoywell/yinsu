"""Report the LOAD-segment alignment of every native library in an APK (16 KB page-size check)."""
import struct
import sys
import zipfile

PAGE = 16384


def load_align(data: bytes) -> int:
    if data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:  # 64-bit little-endian only
        return -1
    e_phoff = struct.unpack_from("<Q", data, 0x20)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 0x36)
    return min(struct.unpack_from("<Q", data, e_phoff + i * e_phentsize + 0x30)[0]
               for i in range(e_phnum)
               if struct.unpack_from("<I", data, e_phoff + i * e_phentsize)[0] == 1)  # PT_LOAD


def main(apk: str) -> int:
    # ZIP-entry alignment is not checked here; run `zipalign -c -P 16 -v 4 <apk>` for that.
    bad = 0
    with zipfile.ZipFile(apk) as z:
        for info in z.infolist():
            if not info.filename.endswith(".so") or not info.filename.startswith("lib/arm64-v8a/"):
                continue
            align = load_align(z.read(info))
            ok = align >= PAGE
            bad += not ok
            print(f"{'OK ' if ok else 'BAD'} {info.filename:<50} LOAD align = {align}")
    print(f"{bad} unaligned" if bad else "all arm64 libraries are 16 KB aligned")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
