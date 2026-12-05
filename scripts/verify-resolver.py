#!/usr/bin/env python3
"""Verify the pinned engine, standalone native binaries, and ELF files inside Python archives."""

import hashlib
import pathlib
import struct
import tarfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
ABI_MODULES = {
    "arm64-v8a": ("natives", 183, 16384),
    "armeabi-v7a": ("natives", 40, 4096),
    "x86_64": ("natives-x86_64", 62, 16384),
}
NATIVE_FILES = {"libpython.so", "libpython.tar.xz.so", "libqjs-cli.so"}
ENGINE_SHA256 = "e8665ed64d6b9172773e812f891fb707a0cb1ee8d9ef4fc1acb00cabee4c5256"


def verify_elf(data: bytes, machine: int, page_size: int) -> bool:
    if data[:4] != bytes((127, 69, 76, 70)):
        return False
    if len(data) < 52 or data[5] != 1:
        raise ValueError("ELF must be little endian")
    elf64 = machine != 40
    if data[4] != (2 if elf64 else 1):
        raise ValueError("wrong ELF class")
    header = struct.unpack_from("<16sHHIQQQIHHHHHH" if elf64 else "<16sHHIIIIIHHHHHH", data)
    if header[2] != machine:
        raise ValueError(f"wrong ELF machine {header[2]}, expected {machine}")
    program_format = "<IIQQQQQQ" if elf64 else "<IIIIIIII"
    if header[9] != struct.calcsize(program_format) or header[5] + header[9] * header[10] > len(data):
        raise ValueError("invalid ELF program headers")
    loads = 0
    for i in range(header[10]):
        ph = struct.unpack_from(program_format, data, header[5] + header[9] * i)
        if ph[0] != 1:  # PT_LOAD
            continue
        loads += 1
        offset, address = ph[2:4] if elf64 else ph[1:3]
        alignment = ph[-1]
        if alignment < page_size or (address - offset) % page_size:
            raise ValueError(f"PT_LOAD alignment {alignment:#x} is not compatible with {page_size:#x}")
    if not loads:
        raise ValueError("no loadable segments")
    return True


def main() -> None:
    engine = ROOT / "main-lib/src/main/res/raw/ytdlp"
    if hashlib.sha256(engine.read_bytes()).hexdigest() != ENGINE_SHA256:
        raise SystemExit("The engine does not match the pinned upstream SHA-256.")
    failures = []
    for abi, (module, machine, page_size) in ABI_MODULES.items():
        path = ROOT / module / "src/main/jniLibs" / abi
        if {file.name for file in path.iterdir()} != NATIVE_FILES:
            failures.append(f"{abi}: native payload does not match the resolver-only allowlist")
            continue
        checked = 0
        for name in ("libpython.so", "libqjs-cli.so"):
            try:
                if not verify_elf((path / name).read_bytes(), machine, page_size):
                    raise ValueError("missing ELF magic")
                checked += 1
            except ValueError as exc:
                failures.append(f"{abi}/{name}: {exc}")
        nested = 0
        with tarfile.open(path / "libpython.tar.xz.so", "r:xz") as archive:
            for member in archive:
                if not member.isfile():
                    continue
                payload = archive.extractfile(member)
                if payload is None:
                    continue
                try:
                    nested += verify_elf(payload.read(), machine, page_size)
                except ValueError as exc:
                    failures.append(f"{abi}/{member.name}: {exc}")
        if not nested:
            failures.append(f"{abi}: missing executable Python libraries inside the archive")
        print(f"{abi}: {checked + nested} ELF files verified for {page_size // 1024} KB pages")
    if failures:
        raise SystemExit("\n".join(failures))


if __name__ == "__main__":
    main()
