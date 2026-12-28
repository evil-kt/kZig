#!/usr/bin/env python3
"""Compose strict graph snapshots, manual channels, strong and weak roots, GC and native workers."""
import argparse
import csv
import time

import hosted
import run as harness
from run import ROOT, KZIG, ZIG, check, run

OUT = ROOT / "build/isolation"
SOURCE = ROOT / "examples/isolation"
NATIVE = [(16, 4, 2), (1, 1, 8), (3, 0, 5), (17, 8, 20), (64, 16, 10), (511, 4, 4),
          (64, 64, 3), (95, 7, 16), (8, 2, 20), (21, 31, 10), (1024, 3, 4)]
GUEST = [(1, 1, 2), (17, 4, 5), (64, 8, 4), (511, 2, 2), (5, 0, 3)]


def expected(nodes, threads, rounds):
    total = 40 * threads + threads * (threads - 1) // 2
    return f"size={nodes} threads={threads} rounds={rounds} total={total}"


def execute(binary, case):
    start = time.monotonic()
    got = run(binary, *map(str, case))
    check(got == expected(*case) + "\n", f"{binary} {case}: {got!r}")
    return round((time.monotonic() - start) * 1000, 3)


def native(writer):
    run(KZIG, "compile", SOURCE, "-o", OUT / "regular.zig", "--stack-traces", "--emit-index",
        "--next", SOURCE, "-o", OUT / "stress.zig", "--gc-stress", "--stack-traces")
    for variant in ("regular", "stress"):
        for mode in ("Debug", "ReleaseFast"):
            binary = OUT / (variant + "-" + mode)
            run(ZIG, "build-exe", OUT / (variant + ".zig"), "-O", mode, "-j2", f"-femit-bin={binary}")
            check(run(binary) == expected(17, 4, 5) + "\n", "default arguments")
            for invalid in [(0, 1, 1), (1025, 1, 1), (1, -1, 1), (1, 65, 1), (1, 1, 0)]:
                run(binary, *map(str, invalid), reject="usage: isolation")
            for case in NATIVE:
                duration = execute(binary, case)
                writer.writerow(["native", variant, mode, *case, duration])
            print("PASS", variant, mode, len(NATIVE), "cases, defaults and invalid arguments")


def cross_program(arch, system):
    target = arch + "-" + system
    folder = OUT / arch
    folder.mkdir(exist_ok=True)
    code = folder / (target + ".zig")
    run(KZIG, "compile", SOURCE, "-o", code, "--target", target, "--gc-stress", "--stack-traces")
    return folder, code, target


def link(code, target, name, *options):
    binary = code.parent / name
    run(ZIG, "build-exe", code, "-target", target, "-O", "ReleaseSafe", "-j2", *options, f"-femit-bin={binary}")
    hosted.verify_format(binary, target)
    return binary


def rosetta(writer):
    _, code, target = cross_program("x86_64", "macos")
    binary = link(code, target, "isolation-macos")
    for case in GUEST:
        writer.writerow([target, "rosetta-stress", "ReleaseSafe", *case, execute(binary, case)])
    print("PASS", target, len(GUEST), "processes")


def linux(arch, writer):
    folder, code, target = cross_program(arch, "linux-musl")
    binaries = [link(code, target, "isolation"), link(code, target, "isolation-libc", "-static", "-lc")]
    (folder / "isolation-cases.inc").write_text("".join(
        '{"%d", "%d", "%d"},\n' % case for case in GUEST
    ))
    init = folder / "init"
    run(ZIG, "cc", "-target", target, "-std=c11", "-static", "-Os", "-Wall", "-Wextra", "-Werror",
        "-I", folder, "tests/platform/isolation-init.c", "-o", init)
    disk = folder / "init.cpio"
    disk.write_bytes(hosted.initramfs([init, *binaries]))
    arm = arch == "aarch64"
    console = "ttyAMA0" if arm else "ttyS0"
    args = ["-M", "virt" if arm else "q35", "-cpu", "cortex-a72" if arm else "max", "-smp", "2", "-m", "512M",
            "-kernel", hosted.kernel(arch), "-initrd", disk, "-append", f"console={console} rdinit=/init quiet panic=-1"]
    harness.boot(target, arch, args, b"KZIG_ISOLATION_OK")
    log = (OUT / (target + ".log")).read_text(errors="replace").splitlines()
    actual = [line for line in log if line.startswith("size=")]
    check(actual == [expected(*case) for case in GUEST] * len(binaries), actual)
    for binary in binaries:
        for case in GUEST:
            writer.writerow([target, binary.name + "-stress", "ReleaseSafe", *case, ""])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--linux-boot", action="store_true")
    parser.add_argument("--rosetta", action="store_true")
    args = parser.parse_args()
    harness.OUT = hosted.OUT = OUT
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "commands.log").write_text("")
    with (OUT / "results.csv").open("w", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["target", "variant", "mode", "nodes", "threads", "rounds", "elapsed_ms"])
        native(writer)
        stream.flush()
        if args.rosetta:
            rosetta(writer)
            stream.flush()
        if args.linux_boot:
            for arch in hosted.ARCHES:
                linux(arch, writer)
                stream.flush()


if __name__ == "__main__":
    main()
