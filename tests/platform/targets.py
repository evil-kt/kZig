#!/usr/bin/env python3
"""Round-trip split kZig target options through the installed CLI and Zig."""
import argparse
import csv
import json
import os
import struct

import run as harness
from run import ROOT, KZIG, ZIG, check, run

OUT = ROOT / "build/targets"
ARCHES = {"amd64": "x86_64", "aarch64": "aarch64", "armv8a": "aarch64"}
# Expected backend triples are independent of the compiler's own parser.
SYSTEMS = {
    ("linux", "glibc"): "linux-gnu",
    ("linux", "musl"): "linux-musl",
    ("linux", "none"): "linux-none",
    ("linux", "auto"): "linux",
    ("windows", "msvc"): "windows-msvc",
    ("windows", "gcc"): "windows-gnu",
    ("windows", "auto"): "windows",
    ("macos", "system"): "macos",
    ("UEFI", "none"): "uefi",
    ("freestanding", "none"): "freestanding",
}


def verify_object(path, arch, system):
    data = path.read_bytes()
    arm = arch == "aarch64"
    if system in ("windows", "UEFI"):
        check(struct.unpack_from("<H", data)[0] == (0xaa64 if arm else 0x8664), path)
    elif system == "macos":
        check(struct.unpack_from("<II", data) == (0xfeedfacf, 0x100000c if arm else 0x1000007), path)
    else:
        check(data[:6] == b"\x7fELF\x02\x01" and struct.unpack_from("<H", data, 18)[0] == (183 if arm else 62), path)
    return len(data)


def main():
    global OUT
    parser = argparse.ArgumentParser()
    parser.add_argument("--direct", action="store_true", help="compile indexed trees through kzig-driver")
    direct = parser.parse_args().direct
    if direct:
        OUT = ROOT / "build/targets-direct"
    extension = ".kza" if direct else ".zig"
    harness.OUT = OUT
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "commands.log").write_text("")
    rows = []
    for arch, zig_arch in ARCHES.items():
        jobs = []
        for system, lib in SYSTEMS:
            name = f"{arch}-{system}-{lib}"
            jobs.append(["tests/testData/inputs/Sample.kt", f"--targetOs={system}", f"--targetArch={arch}",
                         f"--targetLib={lib}", "--emit-index", "--no-runtime",
                         *(["--zig-backend=direct"] if direct else []), "-o", OUT / (name + extension)])
        if os.name == "nt" or os.getenv("KZIG_SEPARATE_JOBS") == "1":
            for job in jobs:
                run(KZIG, "compile", *job)
        else:
            run(KZIG, "compile", *(arg for i, job in enumerate(jobs) for arg in (["--next"] if i else []) + job))
        for (system, lib), suffix in SYSTEMS.items():
            name = f"{arch}-{system}-{lib}"
            target = f"{zig_arch}-{suffix}"
            index = json.loads((OUT / (name + ".kzig.json")).read_text())
            cpu = "generic+v8a" if arch == "armv8a" else None
            check(index["zigTarget"] == target and index.get("zigCpu") == cpu, name)
            check(index["targetLib"] == lib and index["targetOS"] == system.lower(), name)
            check(index["targetArch"] == ("x86_64" if arch == "amd64" else arch), name)
            obj = OUT / (name + ".o")
            if direct:
                run(KZIG, "build-obj", OUT / (name + extension), f"--targetOs={system}", f"--targetArch={arch}",
                    f"--targetLib={lib}", "-O", "ReleaseSmall", "-o", obj)
            else:
                run(ZIG, "build-obj", OUT / (name + extension), "-target", target, "-O", "ReleaseSmall",
                    *([f"-mcpu={cpu}"] if cpu else []), f"-femit-bin={obj}")
            size = verify_object(obj, zig_arch, system)
            rows.append([index["targetArch"], index["targetOS"], lib, target, cpu or "", size])
            print("PASS", name, target, cpu or "", size)
    for name, target, reason in [
        ("amd64-windows-gcc", "x86_64-windows-msvc", "kZig expects x86_64-windows-gnu"),
        ("aarch64-linux-glibc", "aarch64-linux-musl", "kZig expects aarch64-linux-gnu"),
        ("amd64-linux-musl", "aarch64-linux-musl", "kZig expects x86_64-linux-musl"),
        ("armv8a-linux-musl", "aarch64-linux-musl", "kZig expects armv8a"),
        ("aarch64-UEFI-none", "aarch64-windows-msvc", "kZig expects aarch64-uefi"),
    ]:
        if direct:
            run(KZIG, "build-obj", OUT / (name + extension), "--target", target,
                "-o", OUT / "invalid.o", reject=reason)
        else:
            run(ZIG, "build-obj", OUT / (name + extension), "-target", target, "-fno-emit-bin", reject=reason)
        print("PASS rejected", name, "on", target)
    if direct:
        run(KZIG, "build-obj", OUT / "aarch64-linux-none.kza", "--target", "aarch64-linux-none",
            "-lc", "-o", OUT / "invalid.o", reject="-lc conflicts with targetLib=none")
        check(not (OUT / "invalid.o").exists() and not list(OUT.glob("*.zig")), "unexpected driver output")
    else:
        run(ZIG, "build-obj", OUT / "aarch64-linux-none.zig", "-target", "aarch64-linux-none",
            "-lc", "-fno-emit-bin", reject="targetLib=none cannot be compiled with -lc")
    print("PASS rejected targetLib=none with -lc")
    with (OUT / "matrix.csv").open("w", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["targetArch", "targetOS", "targetLib", "zigTarget", "zigCpu", "object_bytes"])
        writer.writerows(rows)


if __name__ == "__main__":
    main()
