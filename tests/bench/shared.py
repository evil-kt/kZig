"""Bounded, repeated shared-GC measurements. Retain raw rows for inspection."""
from collections import defaultdict
import csv
import os
from pathlib import Path
import statistics
import subprocess

root = Path(__file__).resolve().parents[2]
out = root / "build/shared-bench"
out.mkdir(parents=True, exist_ok=True)
exe = out / "measure"
subprocess.run([os.environ.get("ZIG", "zig"), "test", "runtime/gc/shared_bench.zig",
                "-O", "ReleaseFast", "--test-no-exec", f"-femit-bin={exe}"], check=True, cwd=root, timeout=120)
rows = defaultdict(list)
for trial in range(5):
    result = subprocess.run([exe], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=20)
    (out / f"trial-{trial}.log").write_text(result.stdout)
    result.check_returncode()
    lines = [line for line in result.stdout.splitlines() if line.startswith(("yield,", "condition,", "spin,", "policy,"))]
    if len(lines) != 13:
        raise RuntimeError(result.stdout)
    header = lines[0].split(",")
    for item in csv.reader(lines[1:]):
        rows[tuple(item[:2])].append(list(map(int, item[2:])))
with (out / "median.csv").open("w") as handle:
    writer = csv.writer(handle)
    writer.writerow(header)
    for key, values in rows.items():
        writer.writerow([*key, *map(statistics.median, zip(*values))])
print((out / "median.csv").read_text())
