"""Partial specialization A/B, using the same inputs as the previous physical-IR benchmark."""
import csv
import hashlib
import json
import os
import platform
import random
import shutil
import statistics
import subprocess
import tempfile
from pathlib import Path

import generics as g
from physical import inputs, run
from regions import csv_file, quartiles

LABELS = ("off-1", "on-1", "on-2", "off-2")
FLAGS = {"off": "--no-partial-specialization", "on": "--partial-specialization"}
TARGETS = ("virtual16", "virtual64")
MODES = ("ReleaseFast", "ReleaseSmall")


def compile_warm(out):
    cases = inputs()
    for label in LABELS:
        print("JVM", label, flush=True)
        run(out / label, g.KZIG, cases, flags=[FLAGS[label.split("-")[0]]])
    for case in cases:
        for filename in ("bench.kt", "bench.zig", "bench.h"):
            variants = [(out / label / case / filename).read_bytes() for label in LABELS]
            if variants[0] != variants[3] or variants[1] != variants[2]:
                raise RuntimeError("inconsistent repeats " + case)
            changed = filename == "bench.zig" and case in TARGETS
            if (variants[0] != variants[1]) != changed:
                raise RuntimeError(f"unexpected change in {case} {filename}")


def phase(out):
    libs = str(g.KZIG.parent.parent / "lib" / "*")
    subprocess.run([g.java_tool("javac"), "-proc:none", "-cp", libs, "-d", out, g.HERE/"PartialBench.java"],
                   cwd=out, check=True)
    with (out / "phase.csv").open("w") as f:
        subprocess.run([g.java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs,
                        "PartialBench", *inputs()], cwd=out, stdout=f, check=True, timeout=1200)


def compile_pairs(out):
    libs = str(g.KZIG.parent.parent / "lib" / "*")
    with (out / "pairs.csv").open("w") as f:
        subprocess.run([g.java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs,
                        "PartialBench", "--cli", *inputs()], cwd=out, stdout=f, check=True, timeout=1200)


def inspect(out):
    args = [g.KZIG, "compile"]
    for case in inputs():
        for mode in FLAGS:
            folder = out / f"{mode}-1" / case
            if len(args)>2:
                args.append("--next")
            args += [folder/"bench.kt",FLAGS[mode],"--emit-header","--emit-index","--analyze-regions","-o",folder/"bench.zig"]
    g.command(args, out)
    rows = []
    for case in inputs():
        indexes = []
        for mode in FLAGS:
            folder = out / f"{mode}-1" / case
            other = out / f"{mode}-2" / case
            for name in ("bench.h", "bench.zig"):
                if (folder/name).read_bytes() != (other/name).read_bytes():
                    raise RuntimeError(f"index generation changed output: {case} {mode}")
            index = json.loads((folder/"bench.kzig.json").read_bytes())
            indexes.append(index)
            helpers = index.get("extractedRegions", [])
            if len(helpers) != int(mode=="on" and case in TARGETS):
                raise RuntimeError(f"unexpected helper count: {case} {mode}")
            calls = 0
            for helper in helpers:
                symbol = helper["symbol"]
                calls += sum(symbol in f["calls"] for f in index["functions"])
                if calls != g.CASES[case] or (folder/"bench.zig").read_text().count("noinline fn " + symbol + "(") != 1:
                    raise RuntimeError(f"unshared helper: {case}")
            rows.append(dict(case=case,mode=mode,helpers=len(helpers),callers=calls,zig_B=(folder/"bench.zig").stat().st_size,
                             zig_sha256=g.digest(folder/"bench.zig"),header_sha256=g.digest(folder/"bench.h")))
        for key in ("genericIR","specializations","capabilities","specializationRegions"):
            if indexes[0][key] != indexes[1][key]:
                raise RuntimeError(f"unexpected {key} change: {case}")
    csv_file(out / "extractions.csv", rows)


def build(folder, case, variant, mode, cache):
    _, zig_ms = g.command([g.ZIG, "build-obj", "bench.zig", "-O", mode, "-j2", "-fstrip", "--cache-dir", cache,
                           "-femit-bin=bench.o"], folder)
    check = int("kzig_last_error" in (folder/"bench.h").read_text())
    darwin = platform.system() == "Darwin"
    flags = ["-Wl,-dead_strip", "-Wl,-map,symbols.map"] if darwin else ["-Wl,--gc-sections"]
    if case == "chain16":
        flags.append("-DKZIG_CHAIN")
    _, link_ms = g.command([g.CC, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-I.", f"-DHAS_ERROR={check}",
                            g.HERE/"generics.c", "bench.o", *flags, "-o", "app"], folder)
    app = folder/"app"
    # Darwin ld omits temporary l_ symbols even before strip. Its live link
    # map still gives the address and size of every retained function.
    if darwin:
        sections, symbols = (folder/"symbols.map").read_text().split("# Symbols:",1)
        # Unwind entries (FDE) can repeat the name; only count live machine code.
        text = next(l.split() for l in sections.splitlines() if l.split()[2:]==["__TEXT","__text"])
        start, length = int(text[0],16), int(text[1],16)
        helpers = [line for line in symbols.split("# Dead Stripped Symbols:")[0].splitlines()
                   if line.startswith("0x") and "kzt_partial_" in line and
                   start <= int(line.split()[0],16) < start+length]
    else:
        symbols = g.command(["nm", app],folder)[0].splitlines()
        helpers = [s for s in symbols if "kzt_partial_" in s and " t " in s.lower()]
    if len(helpers) != int(variant=="on" and case in TARGETS):
        raise RuntimeError(f"unexpected linked helpers in {case}/{mode}/{variant}: {helpers}")
    text_hash = g.code_id(app)
    _, strip_ms = g.command(["strip", "-x", app], folder)
    if text_hash != g.code_id(app):
        raise RuntimeError(f"strip changed the instruction bytes for {case}/{mode}/{variant}")
    return dict(zig_ms=zig_ms,link_ms=link_ms+strip_ms,file_B=app.stat().st_size,text_B=g.text_bytes(app),
                helpers=len(helpers),instruction_sha256=text_hash)


def native(out):
    sizes = []
    files = {}
    for mode in MODES:
        for i, case in enumerate(inputs()):
            for variant in (("off","on") if i%2==0 else ("on","off")):
                folder = out / mode / case / variant
                folder.mkdir(parents=True,exist_ok=True)
                for f in ("bench.kt","bench.zig","bench.h"):
                    shutil.copyfile(out/f"{variant}-1"/case/f,folder/f)
                row = build(folder,case,variant,mode,folder/"warm")
                sizes.append(dict(case=case,mode=mode,variant=variant,**row))
                files[case,mode,variant] = row
        print("built",mode,flush=True)
    csv_file(out / "sizes.csv", sizes)
    # Fresh kZig and Zig processes. Cache and verification work are outside
    # the build timings. No KLIB. Only the two changed programs need repeats.
    cold = []
    for trial in range(4):
        for case in TARGETS[::1 if trial%2==0 else -1]:
            for variant in (("off","on") if (trial + TARGETS.index(case))%2==0 else ("on","off")):
                folder=out/"ReleaseFast"/case/variant
                _, kzig_ms = g.command([g.KZIG,"compile","bench.kt",FLAGS[variant],"--emit-header","-o","bench.zig"],folder)
                row = build(folder,case,variant,"ReleaseFast",folder/f"cache-{trial}")
                if any(row[k]!=files[case,"ReleaseFast",variant][k] for k in ("file_B","text_B","instruction_sha256")):
                    raise RuntimeError(f"non-repeatable code: {case}/{variant}")
                cold.append(dict(case=case,variant=variant,trial=trial,kzig_ms=kzig_ms,
                                 total_ms=kzig_ms+row["zig_ms"]+row["link_ms"],**row))
        csv_file(out / "cold.csv",cold)
        print("cold",trial,flush=True)


def expected(case, seed, rounds):
    if case == "chain16":
        checksum=2166136261
        for _ in range(8):
            seed=(seed*22695477+1) & g.MASK
            checksum=((checksum ^ (16*seed)) * 16777619) & g.MASK
        return checksum
    base={"specialized64":"work64","erased64":"small64"}.get(case,case)
    return g.oracle(base,seed,rounds)


def runtime(out):
    cases=list(inputs())
    rounds={c: (1 if c=="chain16" else g.BATCH // g.CASES.get(c,64)) for c in cases}
    seeds=[random.Random(4919+i).getrandbits(32) for i in range(25)]
    results={(case,seed):expected(case,seed,rounds[case]) for case in cases for seed in seeds}
    cycles={}
    for mode in MODES:
        for case in cases:
            seed=seeds[-1]
            calibration=50000 if case=="chain16" else 12
            elapsed=[]
            for variant in FLAGS:
                binary=out/mode/case/variant/"app"
                for n in [0,1,3]:
                    g.run_app(binary,n,seed,1,expected(case,seed,n))
                elapsed.append(g.run_app(binary,rounds[case],seed,calibration,results[case,seed]))
            cycles[mode,case]=max(1, round(calibration*30_000_000/max(elapsed)))
    rows=[]
    for trial,seed in enumerate(seeds[:-1]):
        pairs=[(m,c) for m in MODES for c in cases]
        random.Random(6517+trial).shuffle(pairs)
        for mode,case in pairs:
            count=cycles[mode,case]
            calls=count*8*(1 if case=="chain16" else g.BATCH)
            for variant in (("off","on") if (trial+cases.index(case))%2==0 else ("on","off")):
                binary=out/mode/case/variant/"app"
                checksum=results[case,seed]
                elapsed=g.run_app(binary,rounds[case],seed,count,checksum)
                rows.append(dict(case=case,mode=mode,trial=trial,variant=variant,seed=seed,rounds=rounds[case],
                                 cycles=count,calls=calls,checksum=checksum,ns=elapsed,ns_op=round(elapsed/calls,6)))
        if trial%4==3:
            csv_file(out/"runtime.csv",rows)
            print("runtime",trial+1,flush=True)


def thread_time(out):
    # Relink the same Zig objects. The only change is the clock used by the
    # C harness. Keep original run counts, seeds and independently checked hashes.
    sample_cases = (*TARGETS, "work64", "small64")
    for mode in MODES:
        for name in sample_cases:
            for variant in FLAGS:
                folder = out/mode/name/variant
                check = int("kzig_last_error" in (folder/"bench.h").read_text())
                flags = ["-Wl,-dead_strip"] if platform.system()=="Darwin" else ["-Wl,--gc-sections"]
                g.command([g.CC,"-std=c11","-O3","-Wall","-Wextra","-Werror","-I.",f"-DHAS_ERROR={check}",
                           "-DKZIG_THREAD_TIME",g.HERE/"generics.c","bench.o",*flags,"-o","cpu-app"],folder)
    samples=[]
    for row in g.read_rows(out/"runtime.csv"):
        if row["case"] not in sample_cases:
            continue
        binary=out/row["mode"]/row["case"]/row["variant"]/"cpu-app"
        ns=g.run_app(binary,int(row["rounds"]),int(row["seed"]),int(row["cycles"]),int(row["checksum"]))
        samples.append({**row,"ns":ns,"ns_op":round(ns/int(row["calls"]),6)})
    csv_file(out/"thread-time.csv",samples)
    comparisons=[]
    for mode in MODES:
        for case in sample_cases:
            a,b=[[x for x in samples if x["mode"]==mode and x["case"]==case and x["variant"]==v] for v in FLAGS]
            if len(a)!=24 or len(b)!=24:
                raise RuntimeError("incomplete CPU samples")
            changes=[100*(int(y["ns"])/int(x["ns"])-1) for x,y in zip(a,b)]
            lo,md,hi=quartiles(changes)
            comparisons.append(dict(case=case,mode=mode,off_ns=statistics.median(x["ns_op"] for x in a),
                on_ns=statistics.median(x["ns_op"] for x in b),q1_pct=lo,median_pct=md,q3_pct=hi,
                slower_pairs=sum(x>0 for x in changes)))
    csv_file(out/"thread-summary.csv",comparisons)


def validate_extra(out):
    # Include zero-trip, do-while, mutable seed, branching and side-effecting
    # scalar input expressions under checked and optimized Zig configurations.
    source=g.ROOT/"tests/testData/inputs/Partial.kt"
    rows=[]
    for stress in (False,True):
        for variant in FLAGS:
            d=out/("stress" if stress else "regular")/variant
            d.mkdir(parents=True)
            args=[g.KZIG,"compile",source,FLAGS[variant],"--emit-header","--emit-index","-o","partial.zig"]
            if stress:
                args.append("--gc-stress")
            g.command(args,d)
            index=json.loads((d/"partial.kzig.json").read_bytes())
            helpers=index.get("extractedRegions",[])
            if len(helpers)!=(5 if variant=="on" else 0):
                raise RuntimeError(helpers)
            for mode in ("Debug", *MODES):
                g.command([g.ZIG,"build-obj","partial.zig","-O",mode,"-j2","-femit-bin=partial.o"],d)
                g.command([g.CC,"-Wall","-Werror","-Wextra","-std=c11","-I.",g.HERE/"partial.c","partial.o","-o","check"],d)
                result,_=g.command([d/"check"],d)
                rows.append(dict(mode=mode,variant=variant,stress=stress,helpers=len(helpers),result=result.strip()))
    csv_file(out/"extra.csv",rows)


def paired_summary(out):
    records=g.read_rows(out/"pairs.csv")
    columns=("elapsed_ns","cpu_ns","allocated_B")
    pairs={(r["case"],int(r["trial"]),r["mode"]):r for r in records}
    if len(pairs)!=len(records) or len(records)!=24*2*len(inputs()):
        raise RuntimeError("missing or duplicate compiler pairs")
    rows=[]
    for case in [*inputs(),"original11"]:
        names=list(g.CASES) if case=="original11" else [case]
        row={"case":case}
        for col in columns:
            a,b=[[sum(int(pairs[c,t,m][col]) for c in names) for t in range(12)] for m in FLAGS]
            suffix=col.replace("_ns","_ms")
            scale=1 if suffix.endswith("_B") else 1e6
            row["off_"+suffix]=round(statistics.median(a)/scale,4)
            row["on_"+suffix]=round(statistics.median(b)/scale,4)
            row[suffix+"_q1_pct"],row[suffix+"_median_pct"],row[suffix+"_q3_pct"]=quartiles(
                [100*(y/x-1) for x,y in zip(a,b)])
            row[suffix+"_delta"]=round(statistics.median(y-x for x,y in zip(a,b))/scale,4)
        rows.append(row)
    csv_file(out/"paired-summary.csv",rows)


def summarize(out):
    paired_summary(out)
    full = []
    processes = []
    rounds = []
    for label in LABELS:
        processes.append(dict(run=label,**json.loads((out/label/"process.json").read_text())))
        rows = g.read_rows(out/label/"times.csv")
        full.extend(dict(variant=label.split("-")[0],**r) for r in rows if int(r["trial"])>=0)
        for i in range(12):
            group = [r for r in rows if int(r["trial"])==i and r["case"] in g.CASES]
            if len(group)!=11 or {r["case"] for r in group}!=set(g.CASES):
                raise RuntimeError(f"bad input matrix {label} {i}")
            rounds.append(dict(run=label,trial=i,elapsed_ms=sum(int(r["elapsed_ns"]) for r in group)/1e6,
                       cpu_ms=sum(int(r["cpu_ns"]) for r in group)/1e6,allocated_B=sum(int(r["allocated_B"]) for r in group)))
    csv_file(out/"rounds.csv",rounds)
    csv_file(out/"processes.csv",processes)
    ir=g.read_rows(out/"phase.csv")
    sizes=g.read_rows(out/"sizes.csv")
    runtime_rows=g.read_rows(out/"runtime.csv")
    extracts=g.read_rows(out/"extractions.csv")
    cold=g.read_rows(out/"cold.csv")
    compiles=[]
    execution=[]
    for case in inputs():
        code = {"case":case}
        def select(data,mode):
            return [r for r in data if r["case"]==case and r["variant"]==mode]
        for variant in FLAGS:
            jobs=select(full,variant)
            stage=[r for r in ir if r["case"]==case and r["mode"]==variant and int(r["trial"])>=0]
            info, = [r for r in extracts if r["case"] == case and r["mode"] == variant]
            code[f"{variant}_helpers"]=int(info["helpers"])
            if len(jobs)!=24 or len(stage)!=36 or any(r["helpers"]!=info["helpers"] for r in stage):
                raise RuntimeError("bad compiler samples for "+case)
            for title,samples in [("compile",jobs),("ir",stage)]:
                for key,suffix,d in [("elapsed_ns","ms",1e6),("cpu_ns","cpu_ms",1e6),("allocated_B","alloc_B",1)]:
                    code[f"{variant}_{title}_{suffix}"]=round(statistics.median(int(r[key]) for r in samples)/d,4)
            if case in TARGETS:
                builds=select(cold,variant)
                if len(builds)!=4:
                    raise RuntimeError("bad cold build count")
                for key in ("kzig_ms","zig_ms","link_ms","total_ms"):
                    code[f"{variant}_cold_{key}"]=round(statistics.median(float(r[key]) for r in builds),3)
        compiles.append(code)
        for mode in MODES:
            result = dict(case=case,mode=mode)
            samples={}
            for variant in FLAGS:
                meta,=[s for s in select(sizes,variant) if s["mode"]==mode]
                for key in ("file_B","text_B","helpers"):
                    result[f"{variant}_{key}"]=int(meta[key])
                group=[r for r in select(runtime_rows,variant) if r["mode"]==mode]
                if [int(r["trial"]) for r in group]!=list(range(24)):
                    raise RuntimeError("missing runtime sample")
                samples[variant]=group
                result[f"{variant}_ns_op"]=round(statistics.median(float(r["ns_op"]) for r in group),4)
            deltas=[]
            for a,b in zip(samples["off"],samples["on"]):
                if any(a[k]!=b[k] for k in ("seed","calls","checksum","cycles","rounds")):
                    raise RuntimeError("not paired runtime inputs")
                deltas.append(100*(int(b["ns"])/int(a["ns"])-1))
            result["paired_q1_pct"],result["paired_median_pct"],result["paired_q3_pct"]=quartiles(deltas)
            execution.append(result)
    keys=list(dict.fromkeys(key for row in compiles for key in row))
    csv_file(out/"compiler.csv",[{k:row.get(k,"") for k in keys} for row in compiles])
    csv_file(out/"execution.csv",execution)


def main():
    root=g.ROOT/"build/partial-bench"
    root.mkdir(parents=True,exist_ok=True)
    out=Path(tempfile.mkdtemp(prefix="compare-",dir=root))
    print(out,flush=True)
    compile_warm(out)
    phase(out)
    inspect(out)
    native(out)
    runtime(out)
    thread_time(out)
    compile_pairs(out)
    validate_extra(out)
    summarize(out)
    print((out/"execution.csv").read_text())


if __name__=="__main__":
    main()
