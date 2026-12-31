"""Time tracking on/off in one warm JVM and cross-check code generation for every job."""
import argparse
import csv
import os
import random
import statistics
import subprocess
import tempfile
from pathlib import Path

from generics import HERE, ROOT, KZIG, java_tool, read_rows, source


def chain():
    lines = ["import kzig.*", "interface P"]
    lines += [f"data class V{i}(val n:Int):P" for i in range(16)]
    lines += [f"fun <T:P> f{i}(x:T):T = f{i+1}(x)" for i in range(23)]
    lines += ["fun <T:P> f23(x:T):T=x",
              "@CExport fun bench(n:Int):Int=" + "+".join(f"f0(V{i}(n)).n" for i in range(16))]
    return "\n".join(lines) + "\n"


def samples():
    return {
        "plain": "import kzig.*\n@CExport fun bench(x:Int):Int=x+1\n",
        **{case: source(case, "shared") for case in ("small1", "small16", "small64", "work64", "mixed16", "method16")},
        "erased64": source("small64", "erased"),
        "chain16": chain(),
    }


def report(output, cases, trials):
    rows = read_rows(output / "times.csv")
    with (output / "summary.csv").open("w", newline="") as stream:
        csvout = csv.writer(stream, lineterminator="\n")
        csvout.writerow(["case", "pairs", "off_ms", "on_ms", "paired_delta_pct", "q1_pct", "q3_pct",
                         "cpu_delta_pct", "cpu_q1_pct", "cpu_q3_pct", "analysis_us", "analysis_alloc_B", "paired_alloc_delta_B"])
        for case in cases:
            def series(mode, field):
                idx = {int(r["trial"]): int(r[field]) for r in rows if r["case"] == case and r["mode"] == mode}
                return [idx[i] for i in range(trials)]
            off = series("off", "elapsed_ns")
            on = series("on", "elapsed_ns")
            def changes(before, after):
                ratios = [100 * (b / a - 1) for a, b in zip(before, after)]
                low, middle, high = statistics.quantiles(ratios, n=4, method="inclusive")
                return [round(x, 3) for x in (middle, low, high)]
            allocation = [a - b for a, b in zip(series("on", "allocated_B"), series("off", "allocated_B"))]
            csvout.writerow([case, trials, round(statistics.median(off)/1e6, 3), round(statistics.median(on)/1e6, 3),
                *changes(off, on), *changes(series("off", "cpu_ns"), series("on", "cpu_ns")),
                round(statistics.median(series("profile", "analysis_ns"))/1e3, 3),
                statistics.median(series("profile", "analysis_B")), statistics.median(allocation)])
    print((output / "summary.csv").read_text())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--quick", action="store_true", help="validate the harness with a shorter run")
    args = parser.parse_args()
    warmups, trials = (1, 2) if args.quick else (12, 12)
    cases = samples()
    root = ROOT / "build/dependency-bench"
    root.mkdir(exist_ok=True, parents=True)
    output = Path(tempfile.mkdtemp(dir=root, prefix="run-"))
    print(output, flush=True)
    for case, text in cases.items():
        folder = output / case
        folder.mkdir()
        (folder / "bench.kt").write_text(text)
    with (output / "jobs.csv").open("w") as jobs:
        for trial in range(-warmups, trials):
            order = list(cases)
            random.Random(2961 + trial).shuffle(order)
            for case in order:
                modes = "on,off" if (trial + list(cases).index(case)) % 2 else "off,on"
                jobs.write(f"{case},{trial},{modes}\n")
    libs = str(KZIG.parent.parent / "lib" / "*")
    subprocess.run([java_tool("javac"), "-proc:none", "-cp", libs, "-d", output, HERE / "DependencyBench.java"],
                   cwd=output, check=True)
    with (output / "times.csv").open("w") as log:
        subprocess.run([java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs, "DependencyBench"],
                       cwd=output, stdout=log, check=True, timeout=1200)
    report(output, cases, trials)


if __name__ == "__main__":
    main()
