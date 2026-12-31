"""Run against installed old and new CLI distributions with the same JDK and inputs."""
import argparse
import csv
import json
import os
from pathlib import Path
import platform
import random
import statistics
import subprocess
import tempfile

from generics import HERE, ROOT, CASES, KZIG, java_tool, read_rows, source
from dependency import chain


def inputs():
    cases = {case: source(case, "shared") for case in CASES}
    cases["chain16"] = chain()
    cases["specialized64"] = source("work64", "specialized")
    cases["erased64"] = source("small64", "erased")
    return cases


def run(home, cli, cases, warmups=12, trials=12, flags=()):
    home.mkdir(parents=True)
    for case, content in cases.items():
        folder = home / case
        folder.mkdir()
        (folder / "bench.kt").write_text(content)
    with (home / "jobs.csv").open("w") as f:
        for trial in range(-warmups, trials):
            order = list(cases)
            random.Random(7421 + trial).shuffle(order)
            for case in order:
                f.write(f"{case},{trial}\n")
    libs = str(cli.resolve().parent.parent / "lib" / "*")
    subprocess.run([java_tool("javac"), "-proc:none", "-cp", libs, "-d", home, HERE / "PhysicalBench.java"],
                   cwd=home, check=True)
    with (home / "times.csv").open("w") as out:
        child = subprocess.Popen([java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs,
                                  "PhysicalBench", *flags], cwd=home, stdout=out)
        _, status, stats = os.wait4(child.pid, 0)
        child.returncode = os.waitstatus_to_exitcode(status)
        if child.returncode:
            raise RuntimeError(f"{cli} exited {child.returncode}")
    rss = stats.ru_maxrss * (1 if platform.system() == "Darwin" else 1024)
    (home / "process.json").write_text(json.dumps({"peak_rss_B": rss, "os": platform.platform(),
        "java": subprocess.check_output([java_tool("java"), "-version"], stderr=subprocess.STDOUT, text=True).splitlines()[0],
        "heap": "640m", "warmups": warmups, "trials": trials}, indent=2) + "\n")
    print(home.name, "peak RSS", rss, flush=True)


def phase(home, cli, cases, grouped):
    # Both programs use the same handover point. Only constructor/callback
    # plumbing differs between the two installed compiler APIs.
    driver = (HERE / "PhaseBench.java").read_text()
    if grouped:
        driver = driver.replace("// PLAN", "var plan = new org.kzig.analysis.FunctionPlanner(false);")
        driver = driver.replace("/* GROUP */", ", plan::plan").replace("/* PLANNER */", ", plan")
    (home / "PhaseBench.java").write_text(driver)
    libs = str(cli.resolve().parent.parent / "lib" / "*")
    subprocess.run([java_tool("javac"), "-proc:none", "-cp", libs, "PhaseBench.java"], cwd=home, check=True)
    with (home / "phase.csv").open("w") as log:
        subprocess.run([java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs, "PhaseBench", *cases],
                       cwd=home, stdout=log, check=True, timeout=1200)


def summarize(output, cases):
    labels = ["before-1", "after-1", "after-2", "before-2"]
    memory = []
    times, phases = {}, {}
    for label in labels:
        d = output / label
        memory.append({"run": label, **json.loads((d / "process.json").read_text())})
        times[label] = read_rows(d / "times.csv")
        phases[label] = read_rows(d / "phase.csv")
        for case in cases:
            for name in ["bench.kt", "bench.zig", "bench.h"]:
                if (d / case / name).read_bytes() != (output / "before-1" / case / name).read_bytes():
                    raise RuntimeError(f"output mismatch: {case}, {label}, {name}")

    def write(name, rows):
        with (output / name).open("w", newline="") as stream:
            writer = csv.DictWriter(stream, rows[0].keys(), lineterminator="\n")
            writer.writeheader()
            writer.writerows(rows)

    write("processes.csv", memory)
    rounds = []
    for label in labels:
        for trial in range(12):
            batch = [r for r in times[label] if int(r["trial"]) == trial and r["case"] in CASES]
            if {r["case"] for r in batch} != set(CASES) or len(batch) != len(CASES):
                raise RuntimeError(f"incomplete benchmark round: {label} {trial}")
            rounds.append(dict(run=label, trial=trial, programs=len(batch),
                               ms=round(sum(int(r["elapsed_ns"]) for r in batch)/1e6, 4),
                               cpu_ms=round(sum(int(r["cpu_ns"]) for r in batch)/1e6, 4),
                               allocated_B=sum(int(r["allocated_B"]) for r in batch)))
    write("rounds.csv", rounds)
    records = []
    for case in cases:
        row = {"case": case}
        for version in ("before", "after"):
            def samples(table):
                return [r for key, values in table.items() if key.startswith(version)
                        for r in values if int(r["trial"]) >= 0 and r["case"] == case]
            stage = samples(phases)
            total = samples(times)
            if len(stage) != 72 or len(total) != 24:
                raise RuntimeError(f"missing samples for {case}, {version}")
            for field in ("logical", "bodies", "emitted"):
                value, = {int(r[field]) for r in stage}
                row[version + "_" + field] = value
            for part, data in (("compile", total), ("ir", stage)):
                for key, output_key in (("elapsed_ns", "ms"), ("cpu_ns", "cpu_ms"), ("allocated_B", "alloc_B")):
                    n = 1 if key.endswith("_B") else 1e6
                    q1, midpoint, q3 = statistics.quantiles([int(r[key])/n for r in data], n=4, method="inclusive")
                    column = f"{version}_{part}_{output_key}"
                    row[column] = round(midpoint, 4)
                    if key == "elapsed_ns":
                        row[column + "_q1"] = round(q1, 4)
                        row[column + "_q3"] = round(q3, 4)
        if (row["before_logical"] != row["after_logical"] or row["before_emitted"] != row["after_emitted"]
                or row["after_bodies"] != row["after_emitted"]):
            raise RuntimeError(f"wrong group count: {case}")
        records.append(row)
    write("summary.csv", records)
    print((output / "summary.csv").read_text())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--before", type=Path, required=True, help="baseline distribution bin/kzig")
    parser.add_argument("--after", type=Path, default=KZIG, help="new distribution bin/kzig")
    opts = parser.parse_args()
    root = ROOT / "build/physical-functions"
    root.mkdir(parents=True, exist_ok=True)
    output = Path(tempfile.mkdtemp(prefix="compare-", dir=root))
    print(output, flush=True)
    cases = inputs()
    compilers = {"before-1": opts.before, "after-1": opts.after, "after-2": opts.after, "before-2": opts.before}
    for label, compiler in compilers.items():
        run(output / label, compiler, cases)
    for label, compiler in compilers.items():
        phase(output / label, compiler, cases, label.startswith("after"))
    summarize(output, cases)


if __name__ == "__main__":
    main()
