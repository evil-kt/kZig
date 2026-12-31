#!/usr/bin/env python3
"""Link a common hosted program for six 64-bit targets and optionally boot Linux."""
import argparse
import hashlib
import os
import platform
from pathlib import Path
import struct
import sys
import zlib

import run as harness
from run import ROOT, KZIG, ZIG, check, run, boot

OUT = ROOT / "build/hosted"
harness.OUT = OUT
ARCHES = ("aarch64", "x86_64")
OBSERVERS = {
    "Snapshot": "pub extern fn kzig_trace(event: u32) void;\npub extern fn kzig_gc_event(event: u32) void;\n",
    "Workers": "pub extern fn kzig_fail_worker_start(i: usize) bool;\n",
    "Monitors": "pub extern fn kzig_monitor_event(event: u32) void;\n",
    "Blocking": "pub extern fn kzig_input_event() void;\n",
}
CASES = ("Locations", "NullableRoots", "Pointers", "Buffers", "Strings", "Shared", "SharedValues", "HandleViews", "Weak", "Atomics", "Monitors", "Tasks", "Workers", "Blocking", "Snapshot", "ScopeTargets", "Trace")


def verify_format(binary, target):
    data = binary.read_bytes()
    arch, system, *_ = target.split("-")
    arm = arch == "aarch64"
    if system == "windows":
        pe = struct.unpack_from("<I", data, 60)[0]
        check(data[:2] == b"MZ" and data[pe:pe+4] == b"PE\0\0", "invalid PE")
        check(struct.unpack_from("<H", data, pe+4)[0] == (0xaa64 if arm else 0x8664), "wrong PE CPU")
        check(struct.unpack_from("<H", data, pe+24+68)[0] == 3, "expected console application")
    elif system == "linux":
        check(data[:6] == b"\x7fELF\x02\x01", "invalid ELF")
        check(struct.unpack_from("<H", data, 18)[0] == (183 if arm else 62), "wrong ELF CPU")
    elif system == "macos":
        check(struct.unpack_from("<II", data) == (0xfeedfacf, 0x100000c if arm else 0x1000007), "wrong Mach-O CPU")
    else:
        raise ValueError(f"unsupported hosted target {target}")


def hosted(target, rosetta, direct):
    folder = OUT / target.split("-")[0]
    folder.mkdir(exist_ok=True)
    code = folder / (target + (".kza" if direct else ".zig"))
    binary = folder / ("hosted" if "-linux-" in target else target + (".exe" if "-windows-" in target else ""))
    arch, os_name, *_ = target.split("-")
    if os_name == "linux":
        selection = ["--targetOS", "linux", "--targetArch", arch, "--targetLib", "musl"]
    elif os_name == "windows":
        selection = [f"--target=windows-{arch}-gcc"]
    else:
        selection = ["--target", target]
    layout = run(KZIG, "compile", "tests/platform/Hosted.kt", "--gc-stress", *selection,
                 *(["--zig-backend=direct"] if direct else []),
                 "--emit-header", "--dump-layout", "--dump-capabilities", "-o", code)
    check(f"zigTarget={target}" in layout.splitlines(), layout)
    check("Frame value C" in layout and "size=24 align=8 fields=[id@0, size@8, tag@16]" in layout, layout)
    check("size=72 align=8 fields=[tag@64, field@0] scan=[24]" in layout, layout)
    if direct:
        run(KZIG, "build-exe", code, *selection, "-O", "ReleaseSmall", "-o", binary)
    else:
        run(ZIG, "build-exe", code, "-target", target, "-O", "ReleaseSmall", "-j2", f"-femit-bin={binary}")
    verify_format(binary, target)
    arch = {"arm64": "aarch64", "amd64": "x86_64"}.get(platform.machine().lower(), platform.machine().lower())
    system = {"Darwin": "macos", "Linux": "linux-musl", "Windows": "windows-gnu"}.get(platform.system())
    status = "linked"
    if target == f"{arch}-{system}" or (rosetta and system == "macos" and target == "x86_64-macos"):
        check(run(binary) == "hosted 42\n" and run(binary, " ３４ ") == "hosted 34\n", target)
        status = "native" if target.startswith(arch + "-") else "rosetta"
    print("PASS", target, status)
    return [target, str(binary.stat().st_size), status]


def initramfs(files, libraries=()):
    # SVR4 newc, little guest with only the test binaries and a console.
    archive = bytearray()
    def item(name, mode, data=b"", major=0, minor=0):
        encoded = name.encode("ascii") + b"\0"
        fields = (len(archive)+1, mode, 0, 0, 1, 0, len(data), 0, 0, major, minor, len(encoded), 0)
        archive.extend(b"070701" + "".join(f"{i:08x}" for i in fields).encode("ascii"))
        archive.extend(encoded)
        archive.extend(bytes(-len(archive) % 4))
        archive.extend(data)
        archive.extend(bytes(-len(archive) % 4))
    item("dev", 0o040755)
    item("dev/console", 0o020600, major=5, minor=1)
    if libraries:
        item("lib", 0o040755)
        for path in libraries:
            item("lib/" + path.name, 0o100755, path.read_bytes())
    for path in files:
        item(path.name, 0o100755, path.read_bytes())
    item("TRAILER!!!", 0)
    archive.extend(bytes(-len(archive) % 512))
    return archive


def kernel(arch):
    name = "KZIG_LINUX_" + arch.upper()
    path = Path(os.getenv(name, ROOT / ".kzig/kernels" / (arch + "-virt")))
    check(path.is_file(), f"set {name} to the Linux kernel image")
    data = path.read_bytes()
    print("Kernel", arch, hashlib.sha256(data).hexdigest())
    if arch == "aarch64" and data[4:8] == b"zimg":
        check(data[24:28] == b"gzip", "provide uncompressed AArch64 Image or gzip EFI zboot")
        start, length = struct.unpack_from("<II", data, 8)
        data = zlib.decompress(data[start:start+length], 31)
        check(data[56:60] == b"ARMd", "invalid AArch64 Linux Image")
        path = OUT / arch / "Image"
        path.write_bytes(data)
    return path


def linux(arch, direct):
    target = arch + "-linux-musl"
    folder = OUT / arch
    files = [folder / "init", folder / "hosted"]
    cc = (ZIG, "cc", "-target", target, "-std=c11", "-static", "-Os", "-UNDEBUG", "-Wall", "-Wextra", "-Werror")
    run(*cc, "tests/platform/linux-init.c", "-o", files[0])
    jobs = []
    extension = ".kza" if direct else ".zig"
    for case in CASES:
        stem = case.lower()
        source = "tests/tasks/Tasks.kt" if case == "Tasks" else "tests/testData/inputs/" + case + ".kt"
        jobs.append([source, "--target", target, "--gc-stress", "--emit-header",
                     *(["--zig-backend=direct"] if direct else []),
                     *(["--experimental-tasks"] if case == "Tasks" else []),
                     *(["--stack-traces"] if case in ("Trace", "Workers") else []), "-o", folder / (stem + extension)])
    if os.getenv("KZIG_SEPARATE_JOBS") == "1" or os.name == "nt":
        for args in jobs:
            run(KZIG, "compile", *args)
    else:
        run(KZIG, "compile", *(v for i, args in enumerate(jobs) for v in ((["--next"] if i else []) + args)))
    for case in CASES:
        stem = case.lower()
        code = folder / (stem + extension)
        obj = folder / (stem + ".o")
        binary = folder / stem
        caller = "tests/tasks/tasks.c" if case == "Tasks" else "tests/native/" + stem + ".c"
        observer = OBSERVERS.get(case)
        if observer:
            if direct:
                from direct_tree import append_observer
                append_observer(code)
            else:
                with code.open("a") as stream:
                    stream.write(observer)
        if case == "Blocking":
            run(*cc, "-pthread", "-I", folder, "-c", caller, "-o", obj)
            if direct:
                run(KZIG, "build-exe", code, "--link", obj, "--target", target, "-lc", "-O", "ReleaseSafe", "-o", binary)
            else:
                run(ZIG, "build-exe", code, obj, "-target", target, "-lc", "-static", "-O", "ReleaseSafe",
                    "-j2", f"-femit-bin={binary}")
        else:
            flags = ["-lc"] if case == "Workers" else []
            if direct:
                run(KZIG, "build-obj", code, "--target", target, *flags, "-O", "ReleaseSafe", "-o", obj)
            else:
                run(ZIG, "build-obj", code, "-target", target, *flags, "-O", "ReleaseSafe", "-j2", f"-femit-bin={obj}")
            run(*cc, "-pthread", "-DKZIG_STRESS", "-I", folder, caller, obj, "-o", binary)
        verify_format(binary, target)
        files.append(binary)
    image = folder / "init.cpio"
    image.write_bytes(initramfs(files))
    arm = arch == "aarch64"
    console = "ttyAMA0" if arm else "ttyS0"
    args = ["-M", "virt" if arm else "q35", "-cpu", "cortex-a72" if arm else "max", "-smp", "2", "-m", "512M",
            "-kernel", kernel(arch), "-initrd", image, "-append", f"console={console} rdinit=/init quiet panic=-1"]
    name = arch + "-linux"
    boot(name, arch, args, b"KZIG_LINUX_OK 42")
    log = (OUT / (name + ".log")).read_text(errors="replace")
    check(all("PASS /" + case.lower() in log for case in CASES) and log.count("PASS /hosted") == 3, log[-1500:])


def main():
    global OUT
    parser = argparse.ArgumentParser()
    parser.add_argument("--direct", action="store_true", help="use the standalone driver for all kZig programs")
    parser.add_argument("--linux-boot", action="store_true", help="run native C callers inside two diskless Linux guests")
    parser.add_argument("--rosetta", action="store_true", help="execute translated x86_64-macos on Apple Silicon")
    opts = parser.parse_args()
    if opts.direct:
        OUT = harness.OUT = ROOT / "build/hosted-direct"
        sys.path.append(str(ROOT / "tests/native"))
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "commands.log").write_text("")
    rows = []
    for arch in ARCHES:
        for abi in ("linux-musl", "macos", "windows-gnu"):
            rows.append(hosted(arch + "-" + abi, opts.rosetta, opts.direct))
        if opts.linux_boot:
            linux(arch, opts.direct)
            rows[-3][2] = "qemu-linux"
        if opts.direct:
            check(not list(OUT.rglob("*.zig")), "unexpected application Zig source")
        (OUT / "matrix.csv").write_text("target,bytes,result\n" + "".join(",".join(row) + "\n" for row in rows))


if __name__ == "__main__":
    main()
