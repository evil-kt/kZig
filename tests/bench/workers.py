"""Compare an indexed CPU workload serially and in newly created native threads."""
from pathlib import Path
import os
import platform
import subprocess

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/worker-bench"
OUT.mkdir(parents=True, exist_ok=True)
KZIG = os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")
ZIG = os.environ.get("ZIG", "zig")
CC = os.environ.get("CC", "cc")
if platform.system() == "Darwin":
    os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))


def run(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True, timeout=120)


code = OUT / "workers.zig"
run(KZIG, "compile", "tests/bench/Workers.kt", "--emit-header", "-o", code)
run(ZIG, "build-obj", code, "-O", "ReleaseFast", "-lc", f"-femit-bin={OUT / 'workers.o'}")
run(CC, "-pthread", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O3", "-I", OUT,
    "tests/bench/workers.c", OUT / "workers.o", "-o", OUT / "measure")
data = run(OUT / "measure")
(OUT / "results.csv").write_text(data)
print(data)
