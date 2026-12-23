#!/usr/bin/env python3
"""Verify ELF64 PT_LOAD segment alignment >= 16 KB (16384 bytes) for Android 16 compatibility.

Supports checking raw ELF files (.so) or all arm64-v8a .so entries inside an APK/ZIP.
"""
import io
import struct
import sys
import zipfile

PAGE_SIZE_16K = 16384


def check_elf(name: str, data: bytes) -> bool:
    if len(data) < 64 or data[:4] != b"\x7fELF":
        print(f"SKIP {name}: not an ELF file")
        return True
    ei_class = data[4]
    if ei_class != 2:  # 64-bit only
        print(f"SKIP {name}: ELF32 (not 64-bit)")
        return True
    endian = "<" if data[5] == 1 else ">"
    e_phoff = struct.unpack(f"{endian}Q", data[32:40])[0]
    e_phentsize, e_phnum = struct.unpack(f"{endian}HH", data[54:58])
    ok = True
    loads = 0
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        if off + 56 > len(data):
            print(f"FAIL {name}: truncated program header {i}")
            return False
        p_type, _p_flags, p_offset, p_vaddr, _p_paddr, _p_filesz, _p_memsz, p_align = struct.unpack(
            f"{endian}IIQQQQQQ", data[off : off + 56]
        )
        if p_type == 1:  # PT_LOAD
            loads += 1
            if p_align < PAGE_SIZE_16K or (p_align % PAGE_SIZE_16K) != 0:
                print(f"FAIL {name}: PT_LOAD[{i}] align={hex(p_align)} ({p_align} bytes < 16384)")
                ok = False
            elif (p_vaddr % PAGE_SIZE_16K) != (p_offset % PAGE_SIZE_16K):
                print(
                    f"FAIL {name}: PT_LOAD[{i}] vaddr={hex(p_vaddr)} offset={hex(p_offset)} misaligned mod 16KB"
                )
                ok = False
    if ok:
        print(f"PASS {name}: {loads} PT_LOAD segments aligned to >= 16 KB")
    return ok


def main() -> int:
    if len(sys.argv) < 2:
        print("Usage: verify-16kb-elf.py <path-to-.so-or-.apk> [...]", file=sys.stderr)
        return 2
    all_ok = True
    for target in sys.argv[1:]:
        if target.lower().endswith((".apk", ".zip")):
            with zipfile.ZipFile(target, "r") as zf:
                so_entries = [
                    n for n in zf.namelist() if n.startswith("lib/arm64-v8a/") and n.endswith(".so")
                ]
                if not so_entries:
                    print(f"WARN {target}: no lib/arm64-v8a/*.so entries found")
                    all_ok = False
                    continue
                for entry in sorted(so_entries):
                    info = zf.getinfo(entry)
                    with zf.open(info, "r") as f:
                        data = f.read()
                    if not check_elf(f"{target}!{entry}", data):
                        all_ok = False
        else:
            with open(target, "rb") as f:
                data = f.read()
            if not check_elf(target, data):
                all_ok = False
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
