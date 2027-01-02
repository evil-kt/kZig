"""Replay the existing generic workloads and the JVM/SDK suites' generated fixtures.

Run tests/differential/run.py and tests/sdk/run.py first to refresh the reference data.
"""
from pathlib import Path
import os
import subprocess
import sys

from zig_tree import check_trees
from run import ROOT, CC, ZIG, KZIG, MODES, DIRECT

sys.path.insert(0, str(ROOT / "tests/bench"))
from physical import inputs

BUILD = ROOT / "build" / ("direct-corpus" if DIRECT else "ast-corpus")
SDK = ROOT / "build/core-sdk"
DIFF = ROOT / "build/differential"
MEMORY = ("managed", "arena", "strict")
NUMERIC = ("numbers", "unsigned")
PROBES = ("arrays", "characters", "collections", "diagnostics", "exceptions", "edges", "extrema", "factories",
          "limits", "overloads", "search", "text", "abi")


def execute(*args, **kwargs):
    return subprocess.run(args, cwd=ROOT, check=True, timeout=300, **kwargs)


def compile_jobs(jobs):
    for i in range(0, len(jobs), 12):
        args = []
        for job in jobs[i:i + 12]:
            if args:
                args.append("--next")
            args.extend(job)
        result = subprocess.run([KZIG, "compile", *args], cwd=ROOT, capture_output=True, text=True, timeout=300)
        if result.returncode:
            raise RuntimeError(result.stderr[-3000:])


def run_case(name, mode):
    work = BUILD / mode / name
    work.mkdir(exist_ok=True, parents=True)
    if name == "cases":
        folder, caller, header = DIFF, "runner.c", "cases.h"
        expected = (DIFF / "jvm.txt").read_bytes()
    elif name in MEMORY:
        folder, caller, header = SDK / name, "caller.c", "audit.h"
        expected = (SDK / "jvm.txt").read_bytes()
    elif name in NUMERIC:
        folder, caller, header = SDK / name, "numbers.c", "numbers.h"
        # Compare the exact bits to the previously JVM-checked source run.
        # Some libm results legitimately differ from the JVM by a few ulps.
        expected = (folder / (mode + ".txt")).read_bytes()
    elif name == "abi":
        folder, caller, header = ROOT / "tests/sdk/abi", "caller.c", "boundary.h"
        expected = b"PASS 4096\n"
    elif name == "limits":
        folder, caller, header = SDK / name, "caller.c", "limits.h"
        expected = b"PASS 7\n"
    elif name == "characters":
        folder, caller, header = SDK / name, "caller.c", "chars.h"
        expected = execute(folder / mode, stdout=subprocess.PIPE).stdout
    else:
        folder, caller, header = SDK / name, "caller.c", "probe.h"
        expected = (folder / "jvm.txt").read_bytes()
    (work / caller).write_bytes((folder / caller).read_bytes())
    (work / header).write_bytes((BUILD / (name + ".h")).read_bytes())
    obj = work / "unit.o"
    exe = work / "test"
    if DIRECT:
        execute(KZIG, "build-obj", BUILD / (name + ".kza"), "-O", mode, "-o", obj)
    else:
        execute(ZIG, "build-obj", BUILD / (name + ".zig"), "-j2", "-O", mode, f"-femit-bin={obj}")
    execute(CC, "-std=c11", "-O2", work / caller, obj, "-lm", "-o", exe)
    data = (folder / "inputs.txt").read_bytes() if name in ("cases", *NUMERIC) else b""
    actual = execute(exe, input=data, stdout=subprocess.PIPE).stdout
    (work / "output.txt").write_bytes(actual)
    if not actual or actual != expected:
        raise AssertionError(f"AST mismatch for {name} {mode}, see {work}")
    print("PASS", name, mode, len(actual.splitlines()), "output lines")


def program_jobs():
    jobs = []

    def add(name, path, *flags):
        jobs.append([path, *flags, "--emit-header", "-o", BUILD / (name + ".zig")])

    for name, text in inputs().items():
        source = BUILD / (name + ".kt")
        source.write_text(text, encoding="utf-8")
        add(name, source, "--partial-specialization")
    add("cases", DIFF / "Cases.kt")
    for name in MEMORY:
        flags = ["--gc-stress"] if name == "managed" else ["--no-gc", "--single-threaded"]
        add(name, SDK / name / "Cases.kt", "--sdk=core", *flags)
    for name in NUMERIC:
        add(name, SDK / name / "Numbers.kt", "--sdk=core")
    for name in PROBES:
        if name == "abi":
            add(name, ROOT / "tests/sdk/abi/Boundary.kt", "--sdk=core", "--no-runtime", "--no-gc",
                "--no-exceptions", "--single-threaded")
        elif name == "limits":
            add(name, SDK / name / "Limits.kt", "--sdk=core", "--no-gc", "--single-threaded")
        elif name == "characters":
            add(name, SDK / name / "Chars.kt", "--sdk=core", "--no-gc")
        else:
            flags = ["--stack-traces"] if name in ("diagnostics", "exceptions") else []
            add(name, SDK / name / "Probe.kt", "--sdk=core", "--gc-stress", *flags)
    return jobs


def main():
    if not (SDK / "results.json").is_file() or not (DIFF / "jvm.txt").is_file():
        raise SystemExit("Run checkCoreSdk and checkDifferential first to create the reference data.")
    os.environ.setdefault("JAVA_OPTS", "-Xmx1g")
    BUILD.mkdir(exist_ok=True, parents=True)
    jobs = program_jobs()
    if DIRECT:
        from direct_tree import compile_trees
        compile_trees(jobs, compile_jobs)
    else:
        check_trees(ROOT, BUILD, ZIG, jobs, compile_jobs)
    for mode in MODES:
        for name in ("cases", *MEMORY, *NUMERIC, *PROBES):
            run_case(name, mode)
    if DIRECT and (list(BUILD.rglob("*.zig")) or list(BUILD.rglob("*.kzast"))):
        raise AssertionError("direct corpus has unexpected source artifacts")


if __name__ == "__main__":
    main()
