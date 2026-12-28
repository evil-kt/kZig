#!/usr/bin/env python3
"""Compare code, symbols, and behavior for three differently configured roots."""
from pathlib import Path
import os
import platform
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/profiles"
KZIG = os.getenv("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")
ZIG = os.getenv("ZIG", "zig")
CC = os.getenv("CC", "cc")
if sys.platform == "darwin":
    os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))


def run(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True, timeout=90)


def require(test, text):
    if not test:
        raise RuntimeError(text)


def main():
    rows = ["profile,source_bytes,object_bytes,executable_bytes,undefined_symbols"]
    for case, flags in [
        ("Scalar", ["--no-runtime", "--no-gc", "--no-exceptions", "--single-threaded"]),
        ("Region", ["--no-gc", "--single-threaded"]),
        ("Managed", []),
    ]:
        folder = OUT / case
        folder.mkdir(exist_ok=True, parents=True)
        code, obj, exe = (folder / name for name in ("compute.zig", "compute.o", "run"))
        report = run(KZIG, "compile", f"examples/profiles/{case}.kt", "--emit-header",
                     "--dump-capabilities", "--nostd", *flags, "-o", code)
        (folder / "capabilities.txt").write_text(report)
        ccflags = []
        if case == "Region":
            ccflags.append("-DKZIG_SUPPLIED")
            with code.open("a") as output:
                output.write((ROOT / "tests/platform/provider.zig").read_text())
            require("arena" in report and "local-gc" not in report, report)
        elif case == "Managed":
            require("local-gc" in report, report)
        else:
            require("runtime=none" in report, report)
        run(ZIG, "build-obj", code, "-O", "ReleaseFast", f"-femit-bin={obj}")
        symbols = run("nm", obj)
        (folder / "symbols.txt").write_text(symbols)
        imports = run("nm", "-u", obj)
        (folder / "imports.txt").write_text(imports)
        require("compute" in symbols, f"{case}: missing compute")
        if case != "Managed":
            require("kzt_GC" not in symbols and "threadlocal" not in code.read_text(), f"{case}: leaked GC or TLS")
        if case == "Managed":
            require("sched_yield" not in imports, "private heap linked the shared collector lock")
        if case == "Scalar":
            require(not imports.strip(), f"unexpected scalar imports: {imports}")
        run(CC, "-I", folder, *ccflags, ROOT / "tests/platform/profiles.c", obj, "-o", exe)
        run(exe)
        deps = run("otool", "-L", exe) if sys.platform == "darwin" else run("readelf", "-d", exe)
        (folder / "dependencies.txt").write_text(deps)
        rows.append(f"{case},{code.stat().st_size},{obj.stat().st_size},{exe.stat().st_size},{len(imports.splitlines())}")
        print("PASS", rows[-1])
    (OUT / "measurements.csv").write_text("\n".join(rows) + "\n")


if __name__ == "__main__":
    main()
