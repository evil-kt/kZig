"""Paired warm JVM comparison for all physical-function inputs."""
import csv
import os
from pathlib import Path
import subprocess
from statistics import median, quantiles

from physical import inputs
from generics import HERE, ROOT, KZIG, java_tool

OUT = ROOT / "build/zig-ast-bench"
METRICS = ("elapsed_ns", "cpu_ns", "allocated_B")


def measure():
    OUT.mkdir(exist_ok=True, parents=True)
    cases = inputs()
    for name, source in cases.items():
        (OUT / (name + ".kt")).write_text(source, encoding="utf-8")
    libs = str(KZIG.parent.parent / "lib" / "*")
    subprocess.run([java_tool("javac"), "-proc:none", "-cp", libs, "-d", OUT, HERE / "ZigAstBench.java"],
                   cwd=OUT, check=True)
    with (OUT / "pairs.csv").open("w") as output:
        subprocess.run([java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs,
                        "ZigAstBench", *cases], stdout=output, cwd=OUT, check=True, timeout=1200)
    with (OUT / "pairs.csv").open() as f:
        rows = list(csv.DictReader(f))
    samples = {(r["case"], int(r["trial"]), r["backend"]): r for r in rows}
    if len(samples) != len(cases) * 2 * 20 or len(samples) != len(rows):
        raise ValueError("incomplete or duplicate compiler samples")
    summary = []
    for case in [*cases, "all"]:
        selected = cases if case == "all" else [case]
        row = {"case": case}
        for metric in METRICS:
            def totals(backend):
                return [sum(int(samples[name, i, backend][metric]) for name in selected) for i in range(12)]
            old, new = totals("source"), totals("ast")
            changes = [(b / a - 1) * 100 for a, b in zip(old, new)]
            q1, q2, q3 = quantiles(changes, n=4, method="inclusive")
            row.update({f"source_{metric}": median(old), f"ast_{metric}": median(new),
                        f"{metric}_change_q1_pct": round(q1, 3), f"{metric}_change_pct": round(q2, 3),
                        f"{metric}_change_q3_pct": round(q3, 3)})
        summary.append(row)
    with (OUT / "summary.csv").open("w", newline="") as out:
        writer = csv.DictWriter(out, fieldnames=summary[0].keys(), lineterminator="\n")
        writer.writeheader()
        writer.writerows(summary)
    print(summary[-1])


if __name__ == "__main__":
    measure()
