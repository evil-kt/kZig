"""Compare the same input with the conservative and optional temporary policies."""
import os
from pathlib import Path
import platform
import statistics
import subprocess

root = Path(__file__).resolve().parents[2]
compiler = os.environ.get("KZIG", root / "tools/cli/build/install/kzig/bin/kzig")
zig = os.environ.get("ZIG", "zig")
if platform.system() == "Darwin":
    os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))


def run(*args):
    return subprocess.check_output(args, text=True, cwd=root, timeout=90)


for kind, flags in [("conservative", []), ("temporary", ["--optimize-temporaries"])]:
    out = root / "build" / "placement" / kind
    out.mkdir(exist_ok=True, parents=True)
    analysis = run(compiler, "compile", "tests/testData/inputs/Placement.kt", *flags, "--emit-header",
                   "--dump-analysis", "-o", out / "placement.zig")
    (out / "analysis.txt").write_text(analysis)
    run(zig, "build-obj", out / "placement.zig", "-O", "ReleaseFast", f"-femit-bin={out / 'placement.o'}")
    run(os.environ.get("CC", "cc"), "-O3", "-I", out, "tests/bench/placement.c", out / "placement.o", "-o", out / "bench")
    samples = run(out / "bench")
    (out / "samples.txt").write_text(samples)
    print(kind, statistics.median(map(int, samples.splitlines())) / 200, "ns/batch")
    print(analysis)
