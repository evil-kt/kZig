#!/usr/bin/env python3
"""Repeated isolated executions of lifetime- and concurrency-sensitive callers."""
import argparse
import json
from pathlib import Path
import random
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
PROGRAMS = ("shared", "sharedvalues", "handleviews", "monitors", "weak", "atomics",
            "buffers", "snapshot", "scoped", "locations", "trace")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--rounds", type=int, default=64)
    parser.add_argument("--seed", type=int, default=275913)
    parser.add_argument("--stress", action="store_true")
    parser.add_argument("--direct", action="store_true", help="use the standalone driver's completed build")
    options = parser.parse_args()
    if options.rounds < 1:
        parser.error("rounds must be positive")
    suffix = ("-stress" if options.stress else "") + ("-direct" if options.direct else "")
    base = ROOT / "build" / ("native" + suffix)
    groups = json.loads((base / "results.json").read_text())["programs"]
    cases = list(PROGRAMS)
    rng = random.Random(options.seed)
    counters = dict.fromkeys(PROGRAMS, 0)
    start = time.monotonic()
    for i in range(options.rounds):
        for mode in groups:
            rng.shuffle(cases)
            for name in cases:
                if name not in groups[mode]:
                    raise RuntimeError(f"{name} missing in {mode}, run native tests before soak")
                proc = subprocess.run([base / mode / name], cwd=ROOT, capture_output=True, timeout=20)
                if proc.returncode:
                    raise RuntimeError(f"{mode} {name} iteration {i} failed: {proc.returncode} "
                                       f"{proc.stdout[:300]} {proc.stderr[:300]}")
                counters[name] += 1
        if (i + 1) % 16 == 0 or i + 1 == options.rounds:
            print("PASS", i + 1, "rounds", sum(counters.values()), "processes")
    dest = ROOT / "build/reports/kzig" / ("soak" + suffix + ".json")
    dest.parent.mkdir(parents=True, exist_ok=True)
    data = dict(seed=options.seed, rounds=options.rounds, modes=list(groups), counts=counters,
                stress=options.stress, elapsed_s=round(time.monotonic() - start, 2))
    dest.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
