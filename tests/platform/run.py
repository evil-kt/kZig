#!/usr/bin/env python3
"""Cross-compile, link and optionally boot independent kZig program artifacts."""
from pathlib import Path
import argparse
import os
import shlex
import shutil
import struct
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/platform"
KZIG = os.getenv("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")
ZIG = os.getenv("ZIG", "zig")
TOOLS = Path(os.getenv("QEMU_ROOT", ROOT / ".kzig/qemu"))
DATA = Path(os.getenv("QEMU_DATA", TOOLS / "share/qemu"))
BOARD = ROOT / "runtime/platform/virt-aarch64"
DIRECT = False


def check(ok, message):
    if not ok:
        raise RuntimeError(message)


def trace(cmd):
    with (OUT / "commands.log").open("a") as stream:
        stream.write("$ " + shlex.join(map(str, cmd)) + "\n")


def run(*cmd, reject=None):
    trace(cmd)
    result = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, timeout=240)
    text = result.stdout + result.stderr
    with (OUT / "commands.log").open("a") as stream:
        stream.write(text + f"\nexit {result.returncode}\n")
    if reject:
        check(result.returncode and reject in text, f"expected failure mentioning {reject}\n{text}")
    else:
        check(result.returncode == 0, text)
    return text


def compile_source(name, source, target, selection, cpu=None, core=None):
    code = OUT / (name + (".kza" if DIRECT else ".zig"))
    obj = OUT / (name + ".o")
    fixed = core == "isolated"
    flags = ["--no-gc", "--single-threaded"]
    if not fixed: flags.extend(["--no-runtime", "--no-exceptions"])
    inputs = [source,"--nostd"]
    if core:
        library = "tests/platform/sdk-core/isolated" if fixed else "examples/core"
        inputs = [library, "tests/platform/sdk-core/"+Path(source).name, "--sdk=core", "--dump-sdk"]
    if DIRECT:
        flags.append("--zig-backend=direct")
    report = run(KZIG, "compile", *inputs, *selection, *flags, "--dump-capabilities",
                 "--emit-index", "--emit-header", "-o", code)
    if fixed:
        expected = ("kotlin.countOneBits", "kotlin.collections.copyOf", "kotlin.collections.filter",
                    "kotlin.text.substring", "kotlin.text.lowercaseChar", "zig.utf16.range", "isolated:", "arena:")
        check(all(x in report for x in expected) and "local-gc:" not in report, report)
        generated = code.read_text()
        if DIRECT:
            _, dictionary, ids = generated.split("\n\n", 2)
            words = dictionary.splitlines()
            tokens = [words[int(i) - 1] for i in ids.split() if i != "0"]
            def has(seq):
                return any(tokens[i:i + len(seq)] == seq for i in range(len(tokens)))
            fixed_only = has(["FixedBufferAllocator", ".", "init"]) and not has(["ArenaAllocator", ".", "init"])
        else:
            fixed_only = "FixedBufferAllocator.init" in generated and "ArenaAllocator.init(kzt_backing())" not in generated
        check(fixed_only, "a strict-only graph must not request an ambient backing allocator")
    else:
        check("runtime=none" in report,report)
        if core:
            check(all(x in report for x in ("kotlin.countOneBits", "kotlin.rotateLeft", "kotlin.comparisons.maxOf")), report)
            check("kzt_GC" not in code.read_text() and "kzt_std" not in code.read_text(), "unexpected runtime")
    check(f"zigTarget={target}" in report and "targetLib=none" in report, report)
    if cpu:
        check(f"zigCpu={cpu}" in report, report)
    (OUT / (name + ".capabilities")).write_text(report)
    options = [f"-mcpu={cpu}"] if cpu else []
    if fixed and target == "aarch64-freestanding":
        # The bare virt board starts without a memory translation regime.
        # Scalar copies must not issue unaligned SIMD loads. Zig supplies
        # the required memcpy and memset helpers without a system libc.
        options.extend(["-mcpu=generic+strict_align", "-fcompiler-rt"])
    if DIRECT:
        run(KZIG, "build-obj", code, *selection, *options, "-O", "ReleaseSmall", "-o", obj)
    else:
        run(ZIG, "build-obj", code, "-target", target, *options,
            "-O", "ReleaseSmall", f"-femit-bin={obj}")
    return obj


def firmware(arch, basename, core=False):
    target = arch + "-uefi"
    arch_option = "amd64" if arch == "x86_64" else "armv8a"
    cpu = None if arch == "x86_64" else "generic+v8a"
    obj = compile_source(target, "examples/uefi", target,
                         [f"--targetArch={arch_option}", "--targetOs=UEFI", "--targetLib=none"], cpu, core)
    esp = OUT / (arch + "-esp")
    image = esp / "EFI/BOOT" / basename
    image.parent.mkdir(parents=True, exist_ok=True)
    run(ZIG, "build-exe", ROOT / "runtime/platform/uefi.zig", obj,
        "-target", target, *([f"-mcpu={cpu}"] if cpu else []), "-O", "ReleaseSmall", f"-femit-bin={image}")
    data = image.read_bytes()
    start = struct.unpack_from("<I", data, 60)[0]
    machine = {"x86_64": 0x8664, "aarch64": 0xaa64}[arch]
    check(data[start:start+4] == b"PE\x00\x00", "not PE")
    check(struct.unpack_from("<H", data, start + 4)[0] == machine, "wrong architecture")
    check(struct.unpack_from("<H", data, start + 24 + 68)[0] == 10, "not an EFI application")
    print(f"PASS {arch} EFI linked ({len(data)} bytes)")
    return esp


def kernel(core=False):
    obj = compile_source("kernel", "examples/freestanding", "aarch64-freestanding",
                         ["--target", "freestanding-aarch64-none"], core=core)
    image = OUT / "kernel.elf"
    args = [ZIG, "cc", "-target", "aarch64-freestanding", "-ffreestanding", "-fno-stack-protector",
            "-nostdlib", "-O2", BOARD / "start.S", obj, "-Wl,-T," + str(BOARD / "link.ld")]
    if core == "isolated": args.extend(["-mstrict-align", "-Wl,--gc-sections"])
    run(*args, "-o", OUT / "missing.elf", reject="kz_alloc")
    run(*args, BOARD / "provider.c", "-o", image)
    data = image.read_bytes()
    check(data[:4] == b"\x7fELF" and struct.unpack_from("<H", data, 18)[0] == 183, "not AArch64 ELF")
    check(struct.unpack_from("<Q", data, 24)[0] == 0x40080000, "wrong entry")
    if DIRECT:
        run(KZIG, "build-obj", OUT / "kernel.kza", "--target=x86_64-freestanding",
            "-o", OUT / "invalid.o", reject="kZig expects aarch64-freestanding")
    else:
        run(ZIG, "build-obj", OUT / "kernel.zig", "-target", "x86_64-freestanding",
            "-fno-emit-bin", reject="kZig expects aarch64-freestanding")
    print("PASS bare ELF, missing provider and target mismatch")
    return image


def boot(name, arch, extra, marker):
    binary = "qemu-system-" + arch
    configured = os.getenv("QEMU_" + arch.upper())
    executable = configured or (TOOLS / "bin" / binary if (TOOLS / "bin" / binary).is_file() else binary)
    env = os.environ.copy()
    if (TOOLS / "lib").is_dir():
        env["DYLD_LIBRARY_PATH"] = str(TOOLS / "lib")
    log = OUT / (name + ".log")
    cmd = [executable, "-L", DATA, "-display", "none", "-monitor", "none", "-serial", "stdio",
           "-accel", "tcg", "-no-reboot", "-nic", "none", *extra]
    trace(cmd)
    with log.open("wb") as stream:
        proc = subprocess.Popen(cmd, cwd=ROOT, env=env, stdin=subprocess.DEVNULL,
                                stdout=stream, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 60
            while proc.poll() is None and time.monotonic() < deadline:
                if marker in log.read_bytes():
                    break
                time.sleep(0.1)
        finally:
            # UEFI returns to the firmware menu. Only this test guest is stopped.
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
    output = log.read_bytes()
    check(marker in output, f"{name} failed to boot: {output[-900:]!r}")
    print(f"PASS {name} {marker.decode()}")


def boot_efi(arch, esp):
    code = Path(os.getenv("EDK2_" + arch.upper() + "_CODE", DATA / f"edk2-{arch}-code.fd"))
    default_vars = "edk2-i386-vars.fd" if arch == "x86_64" else "edk2-aarch64-vars.fd"
    template = Path(os.getenv("EDK2_" + arch.upper() + "_VARS", DATA / default_vars))
    variables = OUT / f"{arch}-vars.fd"
    shutil.copyfile(template, variables)
    machine = ["-M", "q35", "-cpu", "max", "-vga", "none"] if arch == "x86_64" else [
        "-M", "virt", "-cpu", "cortex-a72"]
    args = [*machine, "-m", "512M", "-drive", f"if=pflash,format=raw,readonly=on,file={code}",
            "-drive", f"if=pflash,format=raw,file={variables}",
            "-drive", f"if=none,id=esp,format=raw,file=fat:ro:{esp},readonly=on",
            "-device", "virtio-blk-pci,drive=esp"]
    boot(arch + "-uefi", arch, args, b"KZIG_UEFI_OK 42")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--boot", action="store_true", help="also boot the images in QEMU with EDK2")
    parser.add_argument("--direct", action="store_true", help="use .kza input for every kZig object")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--core", action="store_const", const="scalar", help="exercise SDK functions without runtime services")
    group.add_argument("--isolated", action="store_const", dest="core", const="isolated",
                       help="exercise the SDK in a fixed strict arena without managed allocation")
    options = parser.parse_args()
    global OUT, DIRECT
    DIRECT = options.direct
    if options.core == "scalar": OUT = ROOT / "build/platform-core"
    if options.core == "isolated": OUT = ROOT / "build/platform-isolated"
    if DIRECT:
        OUT = OUT.with_name(OUT.name + "-direct")
    OUT.mkdir(exist_ok=True, parents=True)
    (OUT / "commands.log").write_text("")
    print("Zig", run(ZIG, "version").strip())
    x64 = firmware("x86_64", "BOOTX64.EFI", options.core)
    arm = firmware("aarch64", "BOOTAA64.EFI", options.core)
    elf = kernel(options.core)
    if options.boot:
        boot("aarch64-bare", "aarch64", ["-M", "virt", "-cpu", "cortex-a72", "-m", "128M", "-kernel", elf],
             b"KZIG_BARE_OK 42")
        boot_efi("x86_64", x64)
        boot_efi("aarch64", arm)


if __name__ == "__main__":
    main()
