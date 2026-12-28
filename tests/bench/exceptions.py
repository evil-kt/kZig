"""Compare explicit propagation and platform unwinding at different failure rates."""
from pathlib import Path
import argparse
import os
import platform
import subprocess

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/exception-bench"
OUT.mkdir(parents=True, exist_ok=True)
KZIG = os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")
ZIG = os.environ.get("ZIG", "zig")
CXX = os.environ.get("CXX", "c++")
if platform.system() == "Darwin":
    os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))


def run(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True, timeout=180)


parser = argparse.ArgumentParser()
parser.add_argument("--stack-traces", action="store_true")
options = parser.parse_args()
if options.stack_traces:
    OUT = OUT / "traces"
    OUT.mkdir(exist_ok=True)
code = OUT / "propagate.zig"
run(KZIG, "compile", "tests/bench/Exceptions.kt", "-o", code, "--no-gc", "--single-threaded",
    *(["--stack-traces"] if options.stack_traces else []))
run(ZIG, "build-obj", code, "-O", "ReleaseFast", "-fstrip", f"-femit-bin={OUT / 'kzig.o'}")
opts = [CXX, "-O3", "-std=c++17", "-Wall", "-Wextra", "-Werror"]
for mode, flag in (("result", "-fno-exceptions"), ("unwind", "-DUNWIND")):
    run(*opts, flag, "-c", "tests/bench/exception-reference.cpp", "-o", OUT / (mode + ".o"))
objects = [OUT / (name + ".o") for name in ("kzig", "result", "unwind")]
for obj in objects:
    print(obj.stem, obj.stat().st_size)
    (OUT / (obj.stem + ".imports")).write_text(run("nm", "-u", obj))
run(*opts, "tests/bench/exception-main.cpp", *objects, "-o", OUT / "measure")
result = run(OUT / "measure")
(OUT / "results.csv").write_text(result)
print(result)
