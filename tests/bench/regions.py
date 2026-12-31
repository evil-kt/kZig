"""Region analysis only. Compare the same compiler with estimation switched off/on."""
import csv
import hashlib
import json
import os
import statistics
import subprocess
import tempfile
from pathlib import Path

from generics import CASES, KZIG, HERE, ROOT, read_rows, java_tool
from physical import inputs, run

LABELS = ("off-1", "on-1", "on-2", "off-2")


def full(output):
    cases = inputs()
    for label in LABELS:
        options = ("--analyze-regions",) if label.startswith("on") else ()
        run(output / label, KZIG, cases, flags=options)
    for label in LABELS:
        for case in cases:
            for filename in ("bench.kt", "bench.zig", "bench.h"):
                if (output / label / case / filename).read_bytes() != (output / LABELS[0] / case / filename).read_bytes():
                    raise RuntimeError(f"output changed in {case} {label} {filename}")


def phase(output):
    libs = str(KZIG.parent.parent / "lib" / "*")
    subprocess.run([java_tool("javac"), "-proc:none", "-cp", libs, "-d", output, HERE / "RegionBench.java"],
                   cwd=output, check=True)
    with (output / "phase.csv").open("w") as log:
        subprocess.run([java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs,
                        "RegionBench", *inputs()], cwd=output, stdout=log, check=True, timeout=1200)


def paired_compile(output):
    # Alternate switches within one JVM to check cross-process noise.
    folder = output / "paired"
    folder.mkdir()
    cases = inputs()
    for name, code in cases.items():
        (folder / name).mkdir()
        (folder / name / "bench.kt").write_text(code)
    with (folder / "jobs.csv").open("w") as jobs:
        for job in (output / LABELS[0] / "jobs.csv").read_text().splitlines():
            case, trial = job.split(",")
            modes = "on,off" if (list(cases).index(case) + int(trial)) % 2 else "off,on"
            jobs.write(f"{job},{modes}\n")
    libs = str(KZIG.parent.parent / "lib" / "*")
    subprocess.run([java_tool("javac"), "-proc:none", "-cp", libs, "-d", folder, HERE / "DependencyBench.java"],
                   cwd=folder, check=True)
    with (folder / "times.csv").open("w") as out:
        subprocess.run([java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs, "DependencyBench", "regions"],
                       cwd=folder, stdout=out, check=True, timeout=1200)


def csv_file(path, rows):
    with path.open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0].keys(), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def report_regions(output):
    # Identical content and flags except the region switch. Use the same
    # relative paths for both index jobs. Neither job is part of timing.
    args = [KZIG, "compile"]
    for name in inputs():
        for mode in ("off", "on"):
            folder = output / f"{mode}-1" / name
            if len(args) > 2:
                args.append("--next")
            args += [folder / "bench.kt", "--emit-header", "--emit-index", "-o", folder / "bench.zig"]
            if mode == "on":
                args.append("--analyze-regions")
    subprocess.run(args, cwd=output, check=True, timeout=360)
    summaries = []
    details = []
    for name in inputs():
        off, on = [output / (mode + "-1") / name for mode in ("off", "on")]
        baseline = json.loads((off / "bench.kzig.json").read_bytes())
        measured = json.loads((on / "bench.kzig.json").read_bytes())
        report = measured.pop("specializationRegions")
        if measured != baseline:
            raise RuntimeError("non-region index difference in " + name)
        for suffix in ("h", "zig"):
            files = [(output / label / name / ("bench." + suffix)).read_bytes() for label in LABELS]
            if len(set(files)) != 1:
                raise RuntimeError("output changed in " + name)
        stats = baseline["specializations"]
        summaries.append(dict(case=name, logical=stats["logicalFunctions"], bodies=stats["emittedFunctions"],
                              **report["stats"], zig_sha256=hashlib.sha256((on / "bench.zig").read_bytes()).hexdigest()))
        for fn in report["functions"]:
            for item in fn["regions"]:
                r = item["region"]
                details.append(dict(case=name, function=fn["name"], region=r["id"], kind=r["kind"],
                    ops=r["operations"], loops=r["loops"], branches=r["branches"],
                    inputs=len(r["inputs"]), outputs=len(r["outputs"]), copies=item["copies"],
                    groups=len(item["groups"]), limits=" ".join(r["limits"]), decision=item["decision"],
                    duplicate=item["duplicateOps"], boundary=item["boundaryOps"], estimate=item["estimatedSavings"]))
    csv_file(output / "regions.csv", summaries)
    csv_file(output / "details.csv", details)


def examples(output):
    # Kept separate from the synthetic matrix. Include the source-dependency case.
    data = ROOT / "tests/testData"
    tests = {name: [data / "inputs" / (name + ".kt")]
             for name in ("Generics", "Inline", "ScopeTargets", "Sharing", "TypeArguments")}
    tests["ScopedModules"] = [data / "inline/app", "--dep", "api=" + str(data / "inline/api")]
    args = [KZIG, "compile"]
    for name, job in tests.items():
        for mode in ("off", "on"):
            if len(args) > 2:
                args.append("--next")
            folder = output / "examples" / name / mode
            args += [*job, "--emit-index", "--emit-header", "-o", folder / "example.zig"]
            if mode == "on":
                args.append("--analyze-regions")
    subprocess.run(args, cwd=output, check=True, timeout=240)
    rows = []
    for name in tests:
        off, on = (output / "examples" / name / mode for mode in ("off", "on"))
        for suffix in ("h", "zig"):
            if (off / ("example." + suffix)).read_bytes() != (on / ("example." + suffix)).read_bytes():
                raise RuntimeError("example output changed: " + name)
        idx = json.loads((on / "example.kzig.json").read_bytes())
        regions = idx.pop("specializationRegions")
        if json.loads((off / "example.kzig.json").read_bytes()) != idx:
            raise RuntimeError("other metadata changed: " + name)
        rows.append(dict(case=name, **regions["stats"]))
    csv_file(output / "examples.csv", rows)


def quartiles(values):
    return [round(x, 4) for x in statistics.quantiles(values, n=4, method="inclusive")]


def timing_report(output):
    full_rows = []
    rounds = []
    processes = []
    for label in LABELS:
        folder = output / label
        rows = read_rows(folder / "times.csv")
        processes.append(dict(run=label, **json.loads((folder / "process.json").read_text())))
        full_rows.extend(dict(run=label, **r) for r in rows if int(r["trial"]) >= 0)
        for trial in range(12):
            group = [r for r in rows if int(r["trial"]) == trial and r["case"] in CASES]
            if len(group) != len(CASES) or set(CASES) != {r["case"] for r in group}:
                raise RuntimeError(f"missing whole-compiler data in {label} {trial}")
            rounds.append(dict(run=label, trial=trial,
                               elapsed_ms=sum(int(r["elapsed_ns"]) for r in group)/1e6,
                               cpu_ms=sum(int(r["cpu_ns"]) for r in group)/1e6,
                               allocated_B=sum(int(r["allocated_B"]) for r in group)))
    csv_file(output / "rounds.csv", rounds)
    csv_file(output / "processes.csv", processes)
    paired = [r for r in read_rows(output / "phase.csv") if int(r["trial"]) >= 0]
    results = []
    for name in inputs():
        row = {"case": name}
        data = {}
        for mode in ("off", "on"):
            compiles = [r for r in full_rows if r["case"] == name and r["run"].startswith(mode)]
            data[mode] = [r for r in paired if r["case"] == name and r["mode"] == mode]
            if len(compiles) != 24 or [int(r["trial"]) for r in data[mode]] != list(range(36)):
                raise RuntimeError(f"incomplete samples {name} {mode}")
            for phase_name, samples in [("compile", compiles), ("ir", data[mode])]:
                for metric, suffix, divisor in [("elapsed_ns", "ms", 1e6), ("cpu_ns", "cpu_ms", 1e6),
                                                ("allocated_B", "alloc_B", 1)]:
                    row[f"{mode}_{phase_name}_{suffix}"] = round(statistics.median(
                        int(r[metric]) / divisor for r in samples), 4)
        profile = [r for r in paired if r["case"] == name and r["mode"] == "profile"]
        if len(profile) != 36:
            raise RuntimeError(f"incomplete profile samples {name}")
        row["region_us"] = round(statistics.median(int(r["region_ns"]) for r in profile)/1e3, 3)
        row["region_alloc_B"] = statistics.median(int(r["region_B"]) for r in profile)
        for field, key in [("cpu_ns", "ir_cpu_pct"), ("elapsed_ns", "ir_elapsed_pct"), ("allocated_B", "ir_alloc_delta_B")]:
            changes = []
            for before, after in zip(data["off"], data["on"]):
                a, b = int(before[field]), int(after[field])
                changes.append(b - a if field == "allocated_B" else 100 * (b/a - 1))
            row[key + "_q1"], row[key], row[key + "_q3"] = quartiles(changes)
        results.append(row)
    csv_file(output / "timings.csv", results)


def paired_report(output):
    raw = read_rows(output / "paired/times.csv")
    values = {(r["case"], int(r["trial"]), r["mode"]): r for r in raw}
    if len(values) != len(raw) or len(values) != len(inputs()) * 24 * 3:
        raise RuntimeError("incomplete or repeated compile pairs")
    pairs = []
    for trial in range(12):
        for name in inputs():
            off, on, prof = (values[name, trial, mode] for mode in ("off", "on", "profile"))
            row = dict(case=name, trial=trial)
            for field in ("elapsed_ns", "cpu_ns", "allocated_B"):
                row["off_" + field] = int(off[field])
                row["on_" + field] = int(on[field])
            row["region_ns"] = int(prof["analysis_ns"])
            row["region_B"] = int(prof["analysis_B"])
            pairs.append(row)
    csv_file(output / "paired.csv", pairs)
    # Paired differences per input. Keep time and allocation denominators
    # separate, with the original eleven cases distinct from the controls.
    for measure in ("elapsed_ns", "cpu_ns", "allocated_B"):
        for field, is_pct in (("abs", False), ("pct", True)):
            deltas = []
            for row in pairs:
                if row["case"] not in CASES:
                    continue
                a, b = row["off_" + measure], row["on_" + measure]
                deltas.append(100*(b/a-1) if is_pct else b-a)
            print("paired", measure, field, quartiles(deltas))


def sensitivity(output):
    rows = read_rows(output / "details.csv")
    candidates = [r for r in rows if r["case"] in CASES and
                  r["decision"] in {"TOO_SMALL", "COST", "CANDIDATE"}]
    table = []
    for threshold in (4, 6, 8, 10):
        for transfer in (0, 1, 2, 4):
            net = []
            for region in candidates:
                # Eligible regions in this cohort have one group and scalar boundaries.
                if int(region["groups"]) != 1:
                    raise RuntimeError("update sensitivity analysis for multiple eligible groups")
                if int(region["ops"]) < threshold:
                    continue
                boundary = 1 + int(region["copies"]) * (1 + transfer * (int(region["inputs"]) + int(region["outputs"])))
                if int(region["duplicate"]) > boundary:
                    net.append(int(region["duplicate"]) - boundary)
            table.append(dict(minimum_ops=threshold, transfer_cost=transfer, candidates=len(net), estimated_savings=sum(net)))
    csv_file(output / "sensitivity.csv", table)


def main():
    root = ROOT / "build/region-bench"
    root.mkdir(parents=True, exist_ok=True)
    output = Path(tempfile.mkdtemp(dir=root, prefix="compare-"))
    print(output, flush=True)
    full(output)
    phase(output)
    paired_compile(output)
    report_regions(output)
    timing_report(output)
    paired_report(output)
    sensitivity(output)
    examples(output)
    print((output / "regions.csv").read_text())


if __name__ == "__main__":
    main()
