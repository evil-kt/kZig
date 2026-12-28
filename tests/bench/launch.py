#!/usr/bin/env python3
"""Measure process reuse and require byte equality for each standalone job."""
from pathlib import Path
import csv
import hashlib
import os
import statistics
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/launch-bench"
KZIG = os.getenv("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")
CASES = [
    ("Records", []), ("Snapshot", ["--gc-stress"]), ("Weak", []), ("Inline", []),
    ("Trace", ["--stack-traces"]), ("ArgCount", ["--no-gc", "--single-threaded"]),
    ("Buffers", []), ("Sample", ["--nostd", "--no-runtime"]),
]


def measure(mode, trial):
    output = OUT / f"{mode} {trial}"
    output.mkdir(exist_ok=True)
    jobs = [[f"tests/testData/inputs/{name}.kt", *flags, "--emit-header", "--emit-index",
             "-o", str(output / (name + ".zig"))] for name, flags in CASES]
    commands = jobs if mode == "separate" else [
        [token for i, job in enumerate(jobs) for token in ((["--next"] if i else []) + job)]]
    start = time.monotonic()
    for args in commands:
        process = subprocess.run([KZIG, "compile", *args], cwd=ROOT, text=True, capture_output=True, timeout=180)
        if process.returncode:
            raise RuntimeError(process.stderr)
    elapsed = round((time.monotonic() - start) * 1000, 2)
    digest = hashlib.sha256()
    for name, _ in CASES:
        for extension in (".zig", ".h", ".kzig.json"):
            data = (output / (name + extension)).read_bytes()
            digest.update(len(data).to_bytes(8, "big"))
            digest.update(data)
    return elapsed, digest.hexdigest()


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    timings = {"separate": [], "reuse": []}
    reference = None
    with (OUT / "results.csv").open("w") as results:
        rows = csv.writer(results)
        rows.writerow(["trial", "mode", "programs", "ms", "sha256"])
        for trial in range(3):
            for mode in (("reuse", "separate") if trial % 2 == 0 else ("separate", "reuse")):
                elapsed, digest = measure(mode, trial)
                if reference is not None and digest != reference:
                    raise RuntimeError(f"output mismatch in {mode}, trial {trial}")
                reference = digest
                timings[mode].append(elapsed)
                rows.writerow([trial, mode, len(CASES), elapsed, digest])
                results.flush()
                print(mode, elapsed, digest[:12])
    print({name: statistics.median(times) for name, times in timings.items()})


if __name__ == "__main__":
    main()
