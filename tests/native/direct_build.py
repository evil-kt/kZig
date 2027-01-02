"""One-step Kotlin to native CLI validation. Keep app sources and outputs separate."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
KZIG = Path(os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")).resolve()
CC = os.environ.get("CC", "cc")


def execute(*args, fail=False):
    proc = subprocess.run(args, cwd=ROOT, capture_output=True, timeout=240)
    if proc.returncode != (1 if fail else 0):
        raise RuntimeError(f"{args}: {proc.returncode}\n{proc.stderr.decode(errors='replace')[:2000]}")
    return proc


def main():
    parent = ROOT / "build/direct-build"
    parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="kZig direct ", dir=parent) as tmp:
        out = Path(tmp)
        sample = ROOT / "tests/testData/inputs/Sample.kt"
        obj = out / "sample.o"
        execute(KZIG, "build-obj", sample, "--emit-header", "--emit-index", "-O", "ReleaseFast", "-o", obj)
        outputs = {x.name: x.read_bytes() for x in out.iterdir()}
        if set(outputs) != {"sample.o", "sample.h", "sample.kzig.json"} or not all(outputs.values()):
            raise AssertionError("unexpected object build output")
        execute(CC, "-I", out, ROOT / "tests/native/caller.c", ROOT / "tests/native/provider.c", obj, "-o", out / "caller")
        execute(out / "caller")
        print("PASS direct object, header, index and C entry")
        # A valid legacy/source-shaped input must not be accepted by the direct command.
        invalid = out / "invalid.kza"
        invalid.write_bytes(b"kzig-ast-v1\n\nexport fn ignored() void {}\n")
        failure = execute(KZIG, "build-obj", invalid, "-o", obj, fail=True)
        if b"UnsupportedVersion" not in failure.stderr:
            raise AssertionError(failure.stderr[:400])
        if any((out / name).read_bytes() != value for name, value in outputs.items()):
            raise AssertionError("failed native lowering changed valid outputs")
        print("PASS rejected legacy input and preserved prior artifacts")
        bc = out / "sample.bc"
        execute(KZIG, "emit-bc", sample, "-o", bc)
        if not bc.read_bytes().startswith((b"BC\xc0\xde", b"\xde\xc0\x17\x0b")):
            raise AssertionError("missing LLVM bitcode")
        print("PASS direct bitcode")
        # Use one Kotlin compilation per ABI to exercise kZig and both Zig stages.
        args = []
        for target in ("x86_64-linux-glibc", "aarch64-linux-musl", "x86_64-windows-msvc", "aarch64-windows-msvc"):
            if args:
                args.append("--next")
            args.extend([sample, "--target", target, "--no-runtime", "-O", "ReleaseSmall", "-o", out / (target + ".o")])
        execute(KZIG, "build-obj", *args)
        for path in out.glob("*-*.o"):
            data = path.read_bytes()
            arm = path.name.startswith("aarch64")
            if "linux" in path.name:
                good = data[:4] == b"\x7fELF" and int.from_bytes(data[18:20], "little") == (183 if arm else 62)
            else:
                good = int.from_bytes(data[:2], "little") == (0xaa64 if arm else 0x8664)
            if not good:
                raise AssertionError(f"wrong target for {path}")
            print("PASS direct cross object", path.stem)
        exe = out / "hello"
        execute(KZIG, "build-exe", ROOT / "examples/hello", "-o", exe, "-O", "ReleaseFast")
        if execute(exe).stdout.decode() != "Hello, kZig!\n20 + 22 = 42\n你好，世界 🌏\n":
            raise AssertionError("unexpected direct program output")
        # A COFF object alone won't exercise the handoff of Windows system
        # imports from the bitcode-only driver to the stock Zig linker.
        for arch, machine in (("aarch64", 0xaa64), ("x86_64", 0x8664)):
            for abi in ("gcc", "msvc"):
                target = f"{arch}-windows-{abi}"
                win = out / (target + ".exe")
                execute(KZIG, "build-exe", ROOT / "examples/hello", "--target", target,
                        "-O", "ReleaseSmall", "-o", win)
                data = win.read_bytes()
                pe = int.from_bytes(data[60:64], "little")
                if (data[:2] != b"MZ" or data[pe:pe+4] != b"PE\0\0" or
                        int.from_bytes(data[pe+4:pe+6], "little") != machine or
                        int.from_bytes(data[pe+92:pe+94], "little") != 3):
                    raise AssertionError(f"wrong Windows console image for {target}")
                print("PASS direct Windows console link", target)
        if list(out.glob("*.lib")) or list(out.glob("*.def")):
            raise AssertionError("temporary import library or definition was published")
        chain = out / "uncaught"
        execute(KZIG, "build-exe", ROOT / "tests/sdk/Uncaught.kt", "--sdk=std",
                "--gc-stress", "--stack-traces", "-O", "ReleaseSmall", "-o", chain)
        report = execute(chain, "7", fail=True).stderr.decode()
        if (report.count("Caused by: ") != 2 or "Uncaught.kt:" not in report or "_Ranges.kt:" not in report or
                not 0 <= report.find("19 (AssertionError) — outer") <
                report.find("5 (IllegalStateException) — middle") <
                report.find("4 (IllegalArgumentException) — Cannot coerce")):
            raise AssertionError(report[:800])
        print("PASS uncaught chain, including SDK cause after GC and arena teardown")
        boundary = out / "boundary"
        execute(KZIG, "build-obj", ROOT / "tests/sdk/ExceptionBoundary.kt", "--sdk=core",
                "--no-gc", "--single-threaded", "--emit-header", "-o", boundary.with_suffix(".o"))
        execute(CC, "-std=c11", "-I", out, ROOT / "tests/sdk/exception_boundary.c",
                boundary.with_suffix(".o"), "-o", boundary)
        execute(boundary)
        print("PASS isolated cause without GC, C assertion error and thread-local error reset")
        if any(f.suffix in (".zig", ".kzast", ".kza") and f != invalid for f in out.iterdir()):
            raise AssertionError("unrequested source or intermediate file")
        print("PASS hosted program with no published intermediate files")


if __name__ == "__main__":
    main()
