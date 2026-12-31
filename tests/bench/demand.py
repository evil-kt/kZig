"""Compare the previous CLI, exhaustive reporting, the demand gate and optimization off."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import statistics
import subprocess
import tempfile

from generics import CASES, HERE, KZIG, ROOT, java_tool, read_rows
from physical import inputs, run
from regions import csv_file, quartiles

MODES = {
    "off": ["--no-partial-specialization"],
    "full": ["--partial-specialization", "--analyze-regions"],
    "demand": ["--partial-specialization"],
}


def processes(out, previous):
    cases = inputs()
    run(out / "before-1", previous, cases, flags=MODES["demand"])
    run(out / "after-1", KZIG, cases, flags=MODES["demand"])
    run(out / "off", KZIG, cases, flags=MODES["off"])


def paired(out, mode):
    libs = str(KZIG.parent.parent / "lib" / "*")
    subprocess.run([java_tool("javac"), "-proc:none", "-cp", libs, "-d", out, HERE / "DemandBench.java"],
                   cwd=out, check=True)
    with (out / (mode + ".csv")).open("w") as log:
        subprocess.run([java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs, "DemandBench",
                        mode, *inputs()], cwd=out, stdout=log, check=True, timeout=2400)


def candidates(index):
    return [(t["template"], r) for t in index["specializationRegions"]["functions"]
            for r in t["regions"] if r["decision"] == "CANDIDATE"]


def cutoff_grid():
    """Exercise both sides of the cost cutoff independently of the original samples."""
    lines=["import kzig.*","interface P { fun score(): Int }"]
    for i in range(4):
        lines.append(f"data class V{i}(val n:Int):P {{ override fun score() = n + {i} }}")
    calls=[]
    for copies in (1,2,3,4):
        for count in (0,1,4,5,6,7,8,9,12,16):
            name=f"mix_{copies}_{count}"
            tail="".join(f"+{j+1}" for j in range(count))
            lines.append(f"fun <T:P> {name}(v:T):Int = v.score(){tail}")
            calls.extend(f"sum+={name}(V{i}(x))" for i in range(copies))
    return "\n".join([*lines,"@CExport fun run(x:Int):Int {", "var sum=0", *calls, "return sum", "}"])+"\n"


def validate(out, previous):
    cases = inputs()
    jobs = {name: [out / "before-1" / name / "bench.kt"] for name in cases}
    data = ROOT / "tests/testData"
    for example in ("Generics", "Inline", "ScopeTargets", "Sharing", "TypeArguments", "Partial"):
        jobs[example] = [data / "inputs" / (example + ".kt")]
    jobs["ScopedModules"] = [data / "inline/app", "--dep", "api=" + str(data / "inline/api")]
    (out / "cutoffs.kt").write_text(cutoff_grid())
    jobs["Cutoffs"] = [out / "cutoffs.kt"]
    (out / "init.kt").write_text("""import kzig.*
interface P { fun score():Int }
data class A(val x:Int):P { override fun score() = x }
data class B(val x:Int):P { override fun score() = x+1 }
class Cfg(val n:Int){ val bonus:Int=n+1 }
fun <T:P> test(item:T):Int {
    val c=Cfg(3)
    var x=item.score()
    var i=0
    while (i<11) { x=(x xor (x ushr 11))*31+1; i++ }
    return x + item.score() + c.bonus
}
@CExport fun run(n:Int) = test(A(n)) + test(B(n))""")
    jobs["Initializer"] = [out / "init.kt"]
    for variant, compiler in [("before", previous), ("full", KZIG), ("demand", KZIG)]:
        args = [compiler.resolve(), "compile"]
        for case, sources in jobs.items():
            dest = out / "audit" / variant / case
            if len(args)>2:
                args.append("--next")
            args += [*sources, *MODES.get(variant,MODES["demand"]), "--emit-header", "--emit-index", "-o", dest / "bench.zig"]
        with (out / (variant + ".log")).open("w") as log:
            subprocess.run(args, cwd=out, stderr=log, check=True, timeout=600)

    records = []
    for case in jobs:
        roots = [out / "audit" / v / case for v in ("before","full","demand")]
        before, full, demand = [json.loads((folder / "bench.kzig.json").read_bytes()) for folder in roots]
        if candidates(before) != candidates(full) or candidates(full) != candidates(demand):
            raise RuntimeError("candidate mismatch " + case)
        for key in ("extractedRegions","genericIR","specializations","capabilities"):
            if before.get(key) != full.get(key) or before.get(key) != demand.get(key):
                raise RuntimeError(f"{case}: changed {key}")
        for name in ("bench.h","bench.zig"):
            paths = [folder / name for folder in roots]
            if case in cases:
                paths += [out / v / case / name for v in ("before-1","after-1")]
            if len({f.read_bytes() for f in paths}) != 1:
                raise RuntimeError(f"{case}: generated {name} changed")
        by_id = {t["template"]:t for t in full["specializationRegions"]["functions"]}
        retained = demand["specializationRegions"]["functions"]
        if any(by_id[t["template"]] != t for t in retained):
            raise RuntimeError("retained region changed " + case)
        gate = demand["regionSelection"]
        ids = [t["template"] for t in retained] + [t["template"] for t in gate["skipped"]]
        if len(retained) != gate["analyzed"] or sorted(ids) != list(range(gate["templates"])):
            raise RuntimeError("incomplete gate report " + case)
        reasons = [t["reason"] for t in gate["skipped"]]
        records.append(dict(case=case,templates=len(by_id),analyzed=len(retained),skipped=len(reasons),
                            reasons=" ".join(reasons),physicalBodies=full["specializations"]["emittedFunctions"],
                            candidates=len(candidates(full)),retained=len(candidates(demand)),
                            helpers=len(demand["extractedRegions"]),
                            zig_sha256=hashlib.sha256((roots[2] / "bench.zig").read_bytes()).hexdigest()))
        if case == "Initializer" and len(demand["extractedRegions"]) != 1:
            raise RuntimeError("ordinary scalar initializer hid a valid loop")
        if case == "Cutoffs":
            valid = {f"mix_{n}_{k}" for n in (1,2,3,4) for k in (0,1,4,5,6,7,8,9,12,16)
                     if k >= 6 and k*(n-1)>3*n+1}
            selected = {by_id[info["template"]]["name"] for info in demand["extractedRegions"]}
            if selected != valid:
                raise RuntimeError(f"unexpected cutoff behavior {selected ^ valid}")
    csv_file(out / "coverage.csv", records)

def describe(out, file, n):
    rows = read_rows(out / (file + ".csv"))
    data = {(r["case"],int(r["trial"]),r["mode"]): r for r in rows if int(r["trial"])>=0}
    cases = list(inputs())
    mode_count = 5 if file=="phase" else 3
    if len(data)!=len(cases)*n*mode_count or len(rows)!=len(cases)*(336 if file=="phase" else 72):
        raise RuntimeError("missing or duplicate samples in " + file)
    result = []
    for name in cases + ["original11", "filtered9", "targets2"]:
        selection = {
            "original11": list(CASES),
            "filtered9": [c for c in CASES if c not in ("virtual16","virtual64")],
            "targets2": ["virtual16","virtual64"],
        }.get(name,[name])
        def series(key, mode):
            return [sum(int(data[c,t,mode][key]) for c in selection) for t in range(n)]
        x = {"case":name}
        for metric, label, scale in (("elapsed_ns","ms",1e6), ("cpu_ns","cpu_ms",1e6),
                                     ("allocated_B","alloc_B",1), ("region_ns","region_us",1000), ("region_B","region_B",1)):
            prof = label.startswith("region_")
            if file!="phase" and prof:
                continue
            samples = {}
            for mode in MODES:
                if prof and mode=="off":
                    continue
                values = series(metric, ("profile-" if prof else "")+mode)
                samples[mode] = values
                x[mode+"_"+label] = round(statistics.median(values)/scale,4)
            for ref in samples:
                if ref=="demand":
                    continue
                pairs = list(zip(samples[ref], samples["demand"]))
                stem = label+"_vs_"+ref
                x[stem+"_delta"] = round(statistics.median(b-a for a,b in pairs)/scale,4)
                low,med,high = quartiles([100*(b/a-1) for a,b in pairs])
                x[stem+"_q1_pct"],x[stem+"_pct"],x[stem+"_q3_pct"] = low,med,high
        result.append(x)
    csv_file(out/(file+"-summary.csv"),result)
    return result


def summarize_processes(out):
    rows=[]
    for name in ("before-1","after-1","off"):
        samples=read_rows(out/name/"times.csv")
        meta=json.loads((out/name/"process.json").read_text())
        totals=[]
        for trial in range(12):
            jobs=[s for s in samples if int(s["trial"])==trial and s["case"] in CASES]
            if len(jobs)!=len(CASES) or {s["case"] for s in jobs}!=set(CASES):
                raise RuntimeError("incomplete round")
            totals.append({k:sum(int(s[k]) for s in jobs) for k in ("elapsed_ns","cpu_ns","allocated_B")})
        rows.append(dict(run=name,**meta,**{k:statistics.median(s[k] for s in totals) for k in totals[0]}))
    csv_file(out/"processes.csv",rows)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--before", type=Path, required=True, help="previous kzig executable with eager region analysis")
    args=parser.parse_args()
    root=ROOT/"build/demand-bench"
    root.mkdir(parents=True,exist_ok=True)
    out=Path(tempfile.mkdtemp(dir=root,prefix="run-"))
    print(out,flush=True)
    previous=args.before.resolve()
    processes(out,previous)
    paired(out,"phase")
    paired(out,"cli")
    validate(out,previous)
    summarize_processes(out)
    for file,n in [("phase",36),("cli",12)]:
        describe(out,file,n)
    print((out/"coverage.csv").read_text())


if __name__=="__main__":
    main()
