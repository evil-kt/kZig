#!/usr/bin/env python3
"""Consume a kZig installation externally. This tool is never launched by the compiler."""
import os
import json
from pathlib import Path
import platform
import re
import shlex
import subprocess
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
STRESS = os.environ.get("KZIG_GC_STRESS") == "1"
DIRECT = "--zig-direct" in sys.argv
AST = "--zig-ast" in sys.argv
if DIRECT and AST:
    raise SystemExit("select one backend at a time")
backend_suffix = "-ast" if AST else "-direct" if DIRECT else ""
BUILD = ROOT / "build" / ("native" + ("-stress" if STRESS else "") + backend_suffix)
DATA = ROOT / "tests/testData/inputs"
KZIG = os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")
CC = os.environ.get("CC", "cc")
ZIG = os.environ.get("ZIG", "zig")
DARWIN = sys.platform == "darwin"
MODES = ("Debug", "ReleaseFast")
STANDARD_CASES = (
    "Records", "Flat", "Collections", "Generics", "Sharing", "ObjectModel", "Variance", "Mutating", "Refs", "Locations", "NullableRoots",
    "Arenas", "Snapshot", "ScopeTargets", "Exceptions", "Failures", "Strings", "Local", "Scalars", "Symbols", "Lexical",
    "Pipeline", "Defaults", "Initializer", "Shared", "SharedValues", "HandleViews", "Weak", "Atomics", "Monitors", "Manual", "Pointers", "Buffers",
)
if DARWIN:
    os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))


RESULTS = {mode: [] for mode in MODES}


def passed(mode, name):
    require(name not in RESULTS[mode], "duplicate result " + name)
    RESULTS[mode].append(name)
    print(f"PASS {mode} {name}")


def require(ok, explanation):
    if not ok:
        raise RuntimeError(explanation)


def run(*args, fail=False, expected=None, timeout=90, stdin=None):
    cmd = list(map(str, args))
    process = subprocess.run(cmd, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             timeout=timeout, input=stdin, text=not isinstance(stdin, bytes))
    if isinstance(process.stdout, bytes):
        process.stdout = process.stdout.decode("utf-8", errors="replace")
    with (BUILD / "commands.log").open("a", errors="backslashreplace") as log:
        log.write(f"$ {shlex.join(cmd)}\n{process.stdout}\nexit {process.returncode}\n")
    require(process.returncode == expected if expected is not None else (process.returncode != 0) == fail,
            f"exit {process.returncode}: {shlex.join(cmd)}\n{process.stdout}")
    return process.stdout


def compile_jobs(jobs):
    # Each job is a fresh compilation. Batch the JVM launch by default but
    # keep a process-per-program lane for diagnostics and parity checks.
    if os.getenv("KZIG_SEPARATE_JOBS") == "1" or os.name == "nt":
        for args in jobs:
            run(KZIG, "compile", *args)
    else:
        parts = [v for i, args in enumerate(jobs) for v in ((["--next"] if i else []) + args)]
        run(KZIG, "compile", *parts, timeout=240)


def build_program(command, name, mode, path, *, pic=False, target=None, link=None):
    flags = ["-O", mode] + (["-fPIC"] if pic else [])
    if DIRECT:
        if target:
            flags.extend(["--target", target])
        if link:
            flags.extend(["--link", link, "-lc"])
        run(KZIG, command, BUILD / (name + ".kza"), *flags, "-o", path, timeout=180)
    else:
        if command == "build-lib":
            flags.append("-static")
        if target:
            flags.extend(["-target", target])
        if link:
            flags.extend([link, "-lc"])
        run(ZIG, command, BUILD / (name + ".zig"), *flags, f"-femit-bin={path}")


def observer(name, declarations):
    if DIRECT:
        from direct_tree import append_observer
        append_observer(BUILD / (name + ".kza"))
    else:
        with (BUILD / (name + ".zig")).open("a") as output:
            output.write(declarations)


def obj(name, out, mode):
    path = out / (name + ".o")
    build_program("build-obj", name, mode, path, pic=True)
    return path


def cc(*args):
    return run(CC, "-std=c11", "-Wall", "-Wextra", "-Werror", "-I", BUILD, *args)


def link_run(out, name, *objects):
    binary = out / name
    run(CC, *objects, "-o", binary)
    run(binary, timeout=15)
    passed(out.name, name)


def case(out, mode, name):
    caller = out / (name + "-caller.o")
    cc(*(["-DKZIG_STRESS"] if STRESS else []), "-c", HERE / (name + ".c"), "-o", caller)
    link_run(out, name, caller, obj(name, out, mode))


def abi(out, mode):
    sample = obj("sample", out, mode)
    symbols = run("nm", "-g", sample)
    (out / "symbols.txt").write_text(symbols)
    for kind, name in [("T", "kt_add"), ("T", "kt_call_c"), ("U", "c_twice")]:
        require(re.search(rf"\b{kind} _?{name}$", symbols, re.M), f"bad symbol {name}\n{symbols}")
    require(not re.search("pthread|kzig_gc|malloc|kotlin", symbols, re.I), "unexpected dependency")
    caller, provider = out / "caller.o", out / "provider.o"
    cc("-fPIC", "-c", HERE / "caller.c", "-o", caller)
    cc("-fPIC", "-c", HERE / "provider.c", "-o", provider)
    missing = run(CC, caller, sample, "-o", out / "missing", fail=True)
    require("c_twice" in missing, "expected an unresolved c_twice")
    header = (BUILD / "sample.h").read_text()
    origin = re.search(r"/\* import (.+?) \*/\nint32_t c_twice\(", header)
    require(origin and origin.group(1) == "Sample.kt:6", "unable to locate C import")
    (out / "missing-symbol.txt").write_text(f"{origin.group(1)}: unresolved c_twice\n{missing}")
    link_run(out, "object", caller, sample, provider)
    static = out / "libsample.a"
    build_program("build-lib", "sample", mode, static)
    link_run(out, "static", caller, static, provider)
    shared = out / ("libsample.dylib" if DARWIN else "libsample.so")
    run(CC, "-dynamiclib" if DARWIN else "-shared", sample, provider, "-o", shared)
    link_run(out, "dynamic", caller, shared)
    deps = run("otool", "-L", shared) if DARWIN else run("readelf", "-d", shared)
    (out / "dependencies.txt").write_text(deps)


def flow(out, mode):
    caller = out / "flow-caller.o"
    cc("-c", HERE / "flow.c", "-o", caller)
    link_run(out, "flow", caller, obj("flow", out, mode), obj("modules", out, mode))


def program_jobs():
    jobs = []

    def generate(name, *args):
        flags = ["--gc-stress"] if STRESS and "--no-gc" not in args else []
        jobs.append([*args, *flags, "--emit-header", "-o", BUILD / (name + ".zig")])

    generate("sample", DATA / "Sample.kt")
    generate("trace", DATA / "Trace.kt", "--stack-traces")
    generate("trace-main", DATA / "Trace.kt", "tests/testData/trace/Main.kt", "--stack-traces")
    generate("tasks", "tests/tasks/Tasks.kt", "--experimental-tasks")
    generate("workers", DATA / "Workers.kt", "--stack-traces")
    generate("worker-app", "examples/workers")
    generate("flow", DATA / "Flow.kt")
    generate("modules", "examples/modules/app", "--dep", "math=examples/modules/lib")
    for name in STANDARD_CASES:
        generate(name.lower(), DATA / (name + ".kt"))
    generate("manualpaths", DATA / "ManualPaths.kt", "--no-gc")
    generate("manualobject", DATA / "ManualObject.kt", "--nostd")
    generate("scoped", "tests/testData/inline/app", "--dep", "api=tests/testData/inline/api")
    generate("contexts", "tests/testData/contexts/app", "--dep", "worker=tests/testData/contexts/lib")
    generate("hello", "examples/hello")
    generate("showcase", "examples/showcase", "--stack-traces", "--emit-index")
    generate("lines", "examples/lines")
    generate("blocking", DATA / "Blocking.kt")
    generate("args", "examples/args")
    generate("argc", DATA / "ArgCount.kt", "--no-gc", "--single-threaded")
    return jobs


def main():
    BUILD.mkdir(exist_ok=True, parents=True)
    (BUILD / "commands.log").write_text("")
    zig = run(ZIG, "version").strip()
    host = run(CC, "-dumpmachine").strip()
    print(f"Zig {zig} / {host} / {platform.system()} {platform.release()}")
    jobs = program_jobs()
    if AST or DIRECT:
        from zig_tree import check_trees, extra_jobs
        jobs.extend(extra_jobs(ROOT, BUILD))
        if DIRECT:
            from direct_tree import compile_trees
            compile_trees(jobs, compile_jobs)
        else:
            check_trees(ROOT, BUILD, ZIG, jobs, compile_jobs)
        for name, target in (("uefi", "x86_64-uefi"), ("bare", "aarch64-freestanding")):
            build_program("build-obj", name, "ReleaseSmall", BUILD / (name + ".o"), target=target)
            print("PASS", target)
    else:
        compile_jobs(jobs)
    observer("monitors", "pub extern fn kzig_monitor_event(event: u32) void;\n")
    observer("workers", "pub extern fn kzig_fail_worker_start(i: usize) bool;\n")
    observer("blocking", "pub extern fn kzig_input_event() void;\n")
    for observed in ["arenas", "snapshot", "exceptions", "manual", "scoped", "contexts"]:
        declarations = "pub extern fn kzig_trace(event: u32) void;\n"
        if observed in ("arenas", "snapshot", "contexts"):
            declarations += "pub extern fn kzig_gc_event(event: u32) void;\n"
        elif observed == "manual":
            declarations += (HERE / "manual_observer.zig").read_text()
        observer(observed, declarations)
    runtime_tests = {}
    for suite in ("task", "memory/ref", "gc/heap", "gc/graph", "gc/shared", "gc/weak"):
        output = run(ZIG, "test", "runtime/" + suite + "_test.zig")
        match = re.search(r"All (\d+) tests passed", output)
        require(match, f"unable to count Zig tests for {suite}")
        runtime_tests[suite] = int(match.group(1))
    for mode in MODES:
        out = BUILD / mode
        out.mkdir(exist_ok=True)
        abi(out, mode)
        flow(out, mode)
        if AST or DIRECT:
            caller = out / "partial-caller.o"
            cc("-c", ROOT / "tests/bench/partial.c", "-o", caller)
            link_run(out, "partial", caller, obj("partial", out, mode))
        for name in STANDARD_CASES:
            case(out, mode, name.lower())
        case(out, mode, "manualpaths")
        case(out, mode, "manualobject")
        cc("-c", ROOT / "tests/tasks/tasks.c", "-o", out / "tasks-caller.o")
        link_run(out, "tasks", out / "tasks-caller.o", obj("tasks", out, mode))
        case(out, mode, "contexts")
        case(out, mode, "scoped")
        build_program("build-exe", "hello", mode, out / "hello")
        check_text = run(out / "hello")
        require(check_text == "Hello, kZig!\n20 + 22 = 42\n你好，世界 🌏\n", repr(check_text))
        passed(mode, "hello")
        case(out, mode, "workers")
        build_program("build-exe", "worker-app", mode, out / "worker-app")
        require(run(out / "worker-app", timeout=15) == "9\n10\n11\n12\nsum = 42\n", "worker ordering")
        passed(mode, "worker-app")
        case(out, mode, "trace")
        build_program("build-exe", "trace-main", mode, out / "trace-main")
        trace = run(out / "trace-main", expected=1).splitlines()
        require(trace == [
            "uncaught kZig exception 5 (IllegalStateException) — failure #9",
            "    at trace.leaf (Trace.kt:5:17)",
            "    at trace.middle (Trace.kt:11:9)",
            "    at trace.trace_check (Trace.kt:22:32)",
            "    at trace.main (Main.kt:3:5)",
        ], "unexpected trace " + repr(trace))
        passed(mode, "trace-main")
        build_program("build-exe", "showcase", mode, out / "showcase")
        for values, start, end in (([], 40, 42), ([-10, 52], -10, 42), ([2147483647, 1], 2147483647, -2147483648)):
            answer = run(out / "showcase", *values, timeout=15)
            require(answer.splitlines() == [
                f"source = Record(id=7, position=Position(x={start}, y=9))",
                f"channel = {end}",
                f"result = Record(id=7, position=Position(x={end}, y=9))",
            ], "unexpected arena result: " + answer)
        passed(mode, "showcase")
        for name in ("args", "argc", "lines"):
            build_program("build-exe", name, mode, out / name)
        require(run(out / "args") == "count=0\n", "argv[0] must be excluded")
        args = ["ice cream", "kZig 🌍", "", "程序", 'a"b', "回归"] * 7
        expected = [f"count={len(args)}"] + [
            f"{i}[{len(arg.encode('utf-16-le')) // 2}]={arg}" for i, arg in enumerate(args)]
        require(run(out / "args", *args).splitlines() == expected, "argument decoding or GC lifetime")
        if os.name == "posix":
            require("exception 4" in run(out / "args", os.fsdecode(b"\xff"), expected=1), "invalid argument encoding")
        passed(mode, "args")
        run(out / "argc", *args, expected=42)
        passed(mode, "argc")
        for payload, answer in (
                ("", "count=0 skipped=0 sum=0"),
                (" ２０\r\n 1\ninvalid\n \n", "count=2 skipped=1 sum=42"),
                ("x" * 8191 + "🌍\r\n12\n9", "count=2 skipped=1 sum=42"),
                (" " * 8191 + "\r\n21", "count=1 skipped=0 sum=42"),
                (" " * 250000 + "21", "count=1 skipped=0 sum=42"),
                ("2\n" * 10000, "count=10000 skipped=0 sum=40000")):
            require(run(out / "lines", "2", stdin=payload).strip() == answer, "line input or integer parsing")
        require("exception 5" in run(out / "lines", stdin=b"\xff\n", expected=1), "invalid input")
        passed(mode, "lines")
        cc("-c", HERE / "blocking.c", "-o", out / "blocking-caller.o")
        build_program("build-exe", "blocking", mode, out / "blocking", link=out / "blocking-caller.o")
        require(run(out / "blocking", timeout=15) == "KZIG_INPUT_OK 42\n", "GC while parked in host I/O")
        passed(mode, "blocking")
        (out / "generics-size.txt").write_text(run("size", out / "generics.o"))
    require(RESULTS["Debug"] == RESULTS["ReleaseFast"], "different native coverage across build modes")
    if DIRECT:
        require(not list(BUILD.rglob("*.zig")) and not list(BUILD.rglob("*.kzast")), "source artifact in direct output")
    report = dict(zig=zig, host=host, stress=STRESS, programs=RESULTS, runtime_tests=runtime_tests)
    (BUILD / "results.json").write_text(json.dumps(report, indent=2) + "\n")
    print(f"Evidence: {BUILD}")


if __name__ == "__main__":
    main()
