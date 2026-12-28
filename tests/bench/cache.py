"""Isolated-process cache experiment. Each cold invocation owns an empty directory."""
from pathlib import Path
import csv
import hashlib
import os
import statistics
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/cache-bench"
KZIG = os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")
OUT.mkdir(exist_ok=True, parents=True)


def compile_case(inputs, cache, event):
    command = [KZIG, "compile", *inputs, "--emit-header", "-o", OUT / "probe.zig"]
    if cache:
        command.extend(["--cache", cache])
    begin = time.monotonic_ns()
    result = subprocess.run(command, cwd=ROOT, timeout=120, capture_output=True, text=True, check=True)
    duration = (time.monotonic_ns() - begin) / 1e6
    if event and f"cache {event}:" not in result.stderr:
        raise RuntimeError(result.stderr)
    payload = (OUT / "probe.zig").read_bytes() + (OUT / "probe.h").read_bytes()
    return duration, hashlib.sha256(payload).hexdigest()


cases = {
    "modules": ["examples/modules/app", "--dep", "math=examples/modules/lib"],
    "records": ["tests/testData/inputs/Records.kt"],
    "refs": ["tests/testData/inputs/Refs.kt"],
}
with (OUT / "timings.csv").open("w") as stream:
    rows = csv.writer(stream)
    rows.writerow(["program", "iteration", "source_ms", "cold_ms", "hit_ms", "sha256"])
    for name, inputs in cases.items():
        timing = []
        for i in range(5):
            with tempfile.TemporaryDirectory(dir=OUT) as fresh:
                plain = compile_case(inputs, None, None)
                cold = compile_case(inputs, fresh, "verified")
                hot = compile_case(inputs, fresh, "hit")
                if plain[1] != cold[1] or plain[1] != hot[1]:
                    raise RuntimeError(f"cache output mismatch: {name}")
                record = [round(t[0], 1) for t in (plain, cold, hot)]
                rows.writerow([name, i, *record, plain[1]])
                stream.flush()
                timing.append(record)
        print(name, "median ms", *map(statistics.median, zip(*timing)), flush=True)
