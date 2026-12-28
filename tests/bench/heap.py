"""Run page-lookup comparisons and measure OS resident memory in separate processes."""
from pathlib import Path
import csv
import os
import platform
import statistics
import subprocess

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/heap-bench"
OUT.mkdir(parents=True, exist_ok=True)
ZIG = os.environ.get("ZIG", "zig")
CC = os.environ.get("CC", "cc")
if platform.system() == "Darwin":
    os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))


def run(*cmd):
    return subprocess.check_output(cmd, cwd=ROOT, text=True, stderr=subprocess.STDOUT, timeout=120)


run(ZIG, "test", "runtime/gc/heap_bench.zig", "-O", "ReleaseFast", "--test-no-exec",
    f"-femit-bin={OUT / 'compare'}")
measurements = run(OUT / "compare")
(OUT / "compare.txt").write_text(measurements)
print(measurements)

run(ZIG, "build-obj", "runtime/gc/rss_bench.zig", "-O", "ReleaseFast", f"-femit-bin={OUT / 'rss.o'}")
run(CC, "-O2", "tests/bench/rss.c", OUT / "rss.o", "-o", OUT / "rss")
rss = {0: [], 1: [], 2: []}
with (OUT / "rss.csv").open("w") as stream:
    writer = csv.writer(stream)
    writer.writerow(["mode", "metadata_bytes", "rss_bytes"])
    for turn in range(7):
        for offset in range(3):
            mode = (turn + offset) % 3
            result = run(OUT / "rss", str(mode)).strip().split(",")
            writer.writerow(result)
            rss[mode].append(int(result[-1]))
print("Peak RSS bytes (medians)", {mode: statistics.median(times) for mode, times in rss.items()})
