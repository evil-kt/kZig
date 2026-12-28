#!/usr/bin/env python3
"""Optional AArch64 guest test with a user-supplied dynamic loader and glibc."""
import argparse
import hashlib
import json
from pathlib import Path
import struct

import hosted
import run as harness
from run import ROOT, KZIG, ZIG, check, run

OUT = ROOT / "build/target-libs"
LOADER = "ld-linux-aarch64.so.1"
LIBRARIES = (LOADER, "libc.so.6", "libpthread.so.0")


def verify_interpreter(path, expected):
    hosted.verify_format(path, "aarch64-linux")
    data = path.read_bytes()
    offset, = struct.unpack_from("<Q", data, 32)
    step, count = struct.unpack_from("<HH", data, 54)
    entries = []
    for i in range(count):
        kind, _, start, _, _, size = struct.unpack_from("<IIQQQQ", data, offset + i * step)
        if kind == 3:  # PT_INTERP
            entries.append(data[start:start + size].rstrip(b"\0").decode("ascii"))
    check(entries == ([expected] if expected else []), f"{path.name} interpreters {entries}")
    if expected:
        check(b"libc.so.6\0" in data, "missing glibc reference")
    print("PASS", path.name, expected or "static")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--glibc-dir", type=Path, required=True, help="directory containing " + ", ".join(LIBRARIES))
    options = parser.parse_args()
    libs = [options.glibc_dir / name for name in LIBRARIES]
    for lib in libs:
        check(lib.is_file(), f"missing AArch64 guest library {lib}")
        hosted.verify_format(lib, "aarch64-linux")
    hosted.OUT = harness.OUT = OUT
    folder = OUT / "aarch64"
    folder.mkdir(parents=True, exist_ok=True)
    (OUT / "commands.log").write_text("")
    init = folder / "init"
    run(ZIG, "cc", "-target", "aarch64-linux-musl", "-static", "-Os", "-DKZIG_TARGET_LIBS",
        "-Wall", "-Wextra", "-Werror", "tests/platform/linux-init.c", "-o", init)
    files = [init]
    for lib, abi in (("glibc", "gnu"), ("musl", "musl")):
        target = "aarch64-linux-" + abi
        source = folder / lib / "sample.zig"
        obj = source.with_suffix(".o")
        binary = folder / "bin" / lib
        binary.parent.mkdir(exist_ok=True)
        run(KZIG, "compile", "tests/testData/inputs/Sample.kt", "--target", "linux-aarch64-" + lib,
            "--no-runtime", "--emit-header", "-o", source)
        run(ZIG, "build-obj", source, "-target", target, "-O", "ReleaseSmall", f"-femit-bin={obj}")
        run(ZIG, "cc", "-target", target, *(["-static"] if lib == "musl" else []), "-O2", "-std=c11",
            "-I", source.parent, "tests/native/caller.c", "tests/native/provider.c", obj, "-o", binary)
        verify_interpreter(binary, "/lib/" + LOADER if lib == "glibc" else None)
        files.append(binary)
    program = folder / "hosted-glibc"
    code = folder / "hosted.zig"
    run(KZIG, "compile", "tests/platform/Hosted.kt", "--targetArch=aarch64", "--targetOs=linux",
        "--targetLib=glibc", "--gc-stress", "-o", code)
    run(ZIG, "build-exe", code, "-target", "aarch64-linux-gnu", "-lc", "-O", "ReleaseSafe",
        "-j2", f"-femit-bin={program}")
    verify_interpreter(program, "/lib/" + LOADER)
    image = folder / "init.cpio"
    image.write_bytes(hosted.initramfs([*files, program], libraries=libs))
    harness.boot("glibc", "aarch64", [
        "-M", "virt", "-cpu", "cortex-a72", "-smp", "2", "-m", "512M",
        "-kernel", hosted.kernel("aarch64"), "-initrd", image,
        "-append", "console=ttyAMA0 rdinit=/init quiet panic=-1",
    ], b"KZIG_LINUX_OK 42")
    log = (OUT / "glibc.log").read_text(errors="replace")
    successes = [line.rstrip() for line in log.splitlines() if line.startswith("PASS /")]
    check(successes == ["PASS /glibc", "PASS /musl", "PASS /hosted-glibc", "PASS /hosted-glibc  ３４"], log)
    evidence = {
        "platform": "aarch64-linux",
        "successes": successes,
        "sha256": {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in [*libs, *files, program]},
    }
    (OUT / "results.json").write_text(json.dumps(evidence, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
