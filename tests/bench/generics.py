#!/usr/bin/env python3
"""Compare nominal, layout-shared and erased generics with an identical C entry."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import platform
import random
import shutil
import statistics
import subprocess
import tempfile
import time

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
OUT = ROOT / "build/generic-bench"
KZIG = Path(os.getenv("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig"))
KZIG = Path(shutil.which(str(KZIG)) or KZIG).resolve()
ZIG = shutil.which(os.getenv("ZIG", "zig")) or "zig"
CC = shutil.which(os.getenv("CC", "cc")) or "cc"
PRIMARY = {
    "small1": 1, "small16": 16, "small64": 64, "mixed16": 16,
    "managed16": 16, "refs16": 16, "method16": 16, "work16": 16,
}
EXTRA = {"work64": 64, "virtual16": 16, "virtual64": 64}
CASES = {**PRIMARY, **EXTRA}
POLICIES = {"specialized": "@Specialized ", "shared": "", "erased": "@Erased "}


def source(case, policy):
    """Only the type parameter annotation varies within each workload."""
    dynamic = case == "method16" or case.startswith("virtual")
    lines = ["import kzig.*", "", "interface P" + (" { fun score(): Int }" if dynamic else "")]
    if case == "managed16":
        lines.append("class Live(val seed: Int)")
    init, body = [], []
    for i in range(CASES[case]):
        width = 2 + (i % 4) * 2 if case == "mixed16" else 2
        fields = ", ".join(f"val f{j}: Int" for j in range(width))
        kind = "class" if case == "refs16" or case.startswith("virtual") else "data class"
        method = f" {{ override fun score() = (f0 + f1) xor {i + 1} }}" if dynamic else ""
        lines.append(f"{kind} V{i}({fields}) : P{method}")
        for branch, name in enumerate(("a", "b")):
            values = []
            for j in range(width):
                value = (i * 16 + branch * 8 + j + 1) * 104729
                op = "+" if j % 2 == 0 else "xor"
                values.append(f"seed {op} {value}")
            init.append(f"    val {name}{i} = V{i}({', '.join(values)})")
        body.append(f"        val v{i} = pick(s, a{i}, b{i})")
        payload = f"v{i}" if dynamic else " + ".join(f"v{i}.f{j}" for j in range(width))
        body.append(f"        s = (s * 1664525 + 1013904223) xor ({payload})")
    result = "Int" if dynamic else "T"
    lines += ["", f"fun <{POLICIES[policy]}T : P> pick(state: Int, a: T, b: T): {result} {{"]
    key = "state"
    if case.startswith(("work", "virtual")):
        key = "x"
        lines += ["    var x = state", "    var j = 0", "    while (j < 40) {",
                  "        x = (x xor (x ushr 11)) * 1664525 + 1013904223",
                  "        j++", "    }"]
    suffix = ".score()" if dynamic else ""
    lines.append(f"    return if ({key} < 0) a{suffix} else b{suffix}")
    seed = "Live(input).seed" if case == "managed16" else "input"
    lines += ["}", "", "@CExport fun bench(input: Int, rounds: Int): Int {",
              f"    val seed = {seed}", *init, "    var s = seed", "    var k = 0",
              "    while (k < rounds) {", *body, "        k++", "    }", "    return s", "}", ""]
    return "\n".join(lines)


def command(argv, cwd):
    start = time.perf_counter_ns()
    proc = subprocess.run(argv, cwd=cwd, capture_output=True, text=True, timeout=180)
    ms = (time.perf_counter_ns() - start) / 1e6
    if proc.returncode:
        raise RuntimeError(f"{cwd}: {argv} exited {proc.returncode}\n{proc.stdout}\n{proc.stderr}")
    return proc.stdout, ms


def order(cases, trial, phase):
    # Randomize workload order, but rotate the first policy in every block.
    rng = random.Random(f"kzig-20261229-{phase}-{trial}")
    for case in rng.sample(cases, len(cases)):
        policies = list(POLICIES)
        random.Random(f"{phase}-{case}").shuffle(policies)
        offset = trial % 3
        for policy in policies[offset:] + policies[:offset]:
            yield case, policy


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def text_bytes(binary):
    if platform.system() == "Darwin":
        data, _ = command(["size", "-m", binary], binary.parent)
        return int(next(l.split()[2] for l in data.splitlines() if "Section __text:" in l))
    data, _ = command(["size", "-A", binary], binary.parent)
    return int(next(l.split()[1] for l in data.splitlines() if l.strip().startswith(".text ")))


def build(folder, mode, cache):
    # Explicit output path, new local cache for each invocation. Reuse global
    # Zig standard library cache. Never link the previous trial's object.
    _, zig = command([ZIG, "build-obj", "bench.zig", "-O", mode, "-j2", "-fstrip",
                      "--cache-dir", cache, "-femit-bin=bench.o"], folder)
    check = int("kzig_last_error" in (folder / "bench.h").read_text())
    flags = ["-Wl,-dead_strip"] if platform.system() == "Darwin" else ["-Wl,--gc-sections"]
    _, link = command([CC, "-std=c11", "-O3", "-Wall", "-Wextra", "-Werror", "-I.",
                       f"-DHAS_ERROR={check}", HERE / "generics.c", "bench.o", *flags, "-o", "app"], folder)
    _, strip = command(["strip", "-x", "app"], folder)
    binary = folder / "app"
    return zig, link + strip, binary.stat().st_size, text_bytes(binary)


def cold(out, cases, trials, append=False):
    # Measure process startup as well as K2, all kZig passes and publishing.
    with (out / "cold.csv").open("a" if append else "w", newline="") as stream:
        rows = csv.writer(stream)
        if not append:
            rows.writerow(["case", "policy", "trial", "kzig_ms", "zig_ms", "link_strip_ms", "total_ms",
                           "file_B", "text_B", "zig_B", "zig_sha256", "header_sha256"])
        fingerprints = {}
        for trial in range(trials):
            for case, policy in order(cases, trial, "cold"):
                folder = out / case / policy
                folder.mkdir(exist_ok=True, parents=True)
                (folder / "bench.kt").write_text(source(case, policy))
                _, compiler = command([KZIG, "compile", "bench.kt", "--emit-header", "-o", "bench.zig"], folder)
                zig, link, size, text = build(folder, "ReleaseFast", folder / f"cache-{trial}")
                sig = (size, text, (folder / "bench.zig").stat().st_size,
                       digest(folder / "bench.zig"), digest(folder / "bench.h"))
                if fingerprints.setdefault((case, policy), sig) != sig:
                    raise RuntimeError(f"non-reproducible code or size for {case}/{policy}: {sig}")
                times = [round(x, 3) for x in (compiler, zig, link, compiler + zig + link)]
                rows.writerow([case, policy, trial, *times, *sig])
                stream.flush()
                print("cold", trial, case, policy, times, size, text, flush=True)


def read_rows(path):
    with path.open(newline="") as stream:
        return list(csv.DictReader(stream))


def java_tool(name):
    return Path(os.environ["JAVA_HOME"]) / "bin" / name if os.getenv("JAVA_HOME") else name


def warm(out, cases, trials, warmups=12):
    libs = str(KZIG.parent.parent / "lib" / "*")
    command([java_tool("javac"), "-proc:none", "-cp", libs, "-d", out, HERE / "WarmGenerics.java"], out)
    jobs = [f"{case},{policy},{trial}\n" for trial in range(-warmups, trials)
            for case, policy in order(cases, trial, "warm")]
    (out / "jobs.csv").write_text("".join(jobs))
    with (out / "warm.csv").open("w") as stream:
        subprocess.run([java_tool("java"), "-Xmx640m", "-cp", "." + os.pathsep + libs, "WarmGenerics", "jobs.csv"],
                       cwd=out, stdout=stream, timeout=1200, check=True)
    if len(read_rows(out / "warm.csv")) != len(jobs):
        raise RuntimeError("missing warm samples")


def inspect(out, cases):
    # Index generation does not belong in the compiler timings.
    args = [KZIG, "compile"]
    for case in cases:
        for policy in POLICIES:
            if len(args) > 2:
                args.append("--next")
            folder = out / case / policy
            args += [folder / "bench.kt", "--emit-header", "--emit-index", "-o", folder / "bench.zig"]
    command(args, out)
    reference = {(r["case"], r["policy"]): r for r in read_rows(out / "cold.csv")}
    with (out / "bodies.csv").open("w", newline="") as stream:
        rows = csv.writer(stream)
        rows.writerow(["case", "policy", "types", "bodies", "box_sites", "virtual_sites", "features"])
        for (case, policy), r in reference.items():
            folder = out / case / policy
            if digest(folder / "bench.zig") != r["zig_sha256"] or digest(folder / "bench.h") != r["header_sha256"]:
                raise RuntimeError(f"index changed generated code: {folder}")
            index = json.loads((folder / "bench.kzig.json").read_text())
            stats = index["specializations"]
            n = CASES[case]
            dynamic = case == "method16" or case.startswith("virtual")
            allowed = n if dynamic else 4 if case == "mixed16" else 1
            bodies = {"specialized": n, "shared": allowed, "erased": 1}[policy]
            refs = case == "refs16" or case.startswith("virtual")
            boxes = 2 * n if policy == "erased" and not refs else 0
            virtual = 2 if policy == "erased" and dynamic else 0
            measured = (stats["logicalFunctions"], stats["emittedFunctions"], stats["boxSites"],
                        stats["virtualCalls"], (folder / "bench.zig").read_text().count("fn kz_pick__"))
            if measured != (n, bodies, boxes, virtual, bodies):
                raise RuntimeError(f"Unexpected lowering in {folder}: {measured}")
            rows.writerow([case, policy, n, bodies, boxes, virtual, " ".join(sorted(index["capabilities"]))])


MASK = (1 << 32) - 1
BATCH = 4096


def oracle(case, seed, rounds):
    """Compute the whole C checksum independently with modulo-2^32 arithmetic."""
    method = case == "method16" or case.startswith("virtual")
    heavy = case.startswith(("work", "virtual"))
    result = 2166136261
    for _ in range(8):
        seed = (seed * 22695477 + 1) & MASK
        pairs = []
        for i in range(CASES[case]):
            # Adjacent pairs of fields use add / xor, respectively.
            count = 1 + (i % 4 if case == "mixed16" else 0)
            values = []
            for base in (16 * i, 16 * i + 8):
                score = sum(seed + j * 104729 + (seed ^ ((j + 1) * 104729))
                            for j in range(base + 1, base + 2 * count, 2))
                values.append((score ^ (i + 1 if method else 0)) & MASK)
            pairs.append(values)
        state = seed
        for _ in range(rounds):
            for left, right in pairs:
                key = state
                if heavy:
                    for _ in range(40):
                        key = ((key ^ (key >> 11)) * 1664525 + 1013904223) & MASK
                score = left if key >= 2**31 else right
                state = ((state * 1664525 + 1013904223) ^ score) & MASK
        result = ((result ^ state) * 16777619) & MASK
    return result


def run_app(binary, rounds, seed, cycles, expected):
    data, _ = command([binary, str(rounds), str(cycles), str(seed)], binary.parent)
    actual, ns = map(int, data.split())
    if expected != actual or (ns <= 0 and rounds > 3):
        raise RuntimeError(f"seed={seed} {binary}, {rounds} rounds: {actual} != {expected}, {ns} ns")
    return ns


def runtime(out, cases, trials):
    # Each process runs two unmeasured cycles, then repeatedly checks eight
    # results per cycle. Use a common seed at a given trial for all policies.
    seeds = [random.Random(4919 + i).getrandbits(32) for i in range(trials + 1)]
    expected = {(case, seed): oracle(case, seed, BATCH // CASES[case]) for case in cases for seed in seeds}
    cycles = {}
    for case, policy in order(cases, 0, "calibrate"):
        rounds, seed = BATCH // CASES[case], seeds[-1]
        binary = out / case / policy / "app"
        for n in [0, 1, 3]:
            run_app(binary, n, seed, 1, oracle(case, seed, n))
        # Target 30 ms. The denominator is always the actual call count.
        elapsed = run_app(binary, rounds, seed, 12, expected[case, seed])
        cycles[case, policy] = max(1, round(12 * 30_000_000 / elapsed))
    with (out / "runtime.csv").open("w", newline="") as stream:
        rows = csv.writer(stream)
        rows.writerow(["case", "policy", "trial", "seed", "rounds", "cycles", "calls", "checksum", "ns", "ns_op"])
        for trial in range(trials):
            seed = seeds[trial]
            for case, policy in order(cases, trial, "runtime"):
                rounds = BATCH // CASES[case]
                count = cycles[case, policy]
                calls = count * 8 * BATCH
                checksum = expected[case, seed]
                elapsed = run_app(out / case / policy / "app", rounds, seed, count, checksum)
                rows.writerow([case, policy, trial, seed, rounds, count, calls, checksum, elapsed,
                               round(elapsed / calls, 6)])
            stream.flush()
            print("runtime", trial, flush=True)


def code_id(binary):
    if platform.system() != "Darwin":
        return ""
    data, _ = command(["otool", "-t", binary], binary.parent)
    # Discard virtual addresses. Hash the complete stream of instruction words.
    words = "".join("".join(line.split()[1:]) for line in data.splitlines()[2:])
    code = bytes.fromhex(words)
    if len(code) != text_bytes(binary):
        raise RuntimeError(f"incomplete text section: {binary}")
    return hashlib.sha256(code).hexdigest()


def sizes(out, cases):
    # A second size-oriented build is cross-checked, never timed as ReleaseFast.
    with (out / "sizes.csv").open("w", newline="") as stream:
        rows = csv.writer(stream)
        rows.writerow(["case", "policy", "mode", "file_B", "text_B", "instruction_hash"])
        for case in cases:
            seed, rounds = 712039, BATCH // CASES[case]
            expected = oracle(case, seed, rounds)
            for policy in POLICIES:
                folder = out / case / policy
                mini = folder / "small"
                mini.mkdir(exist_ok=True)
                for name in ("bench.zig", "bench.h"):
                    shutil.copyfile(folder / name, mini / name)
                build(mini, "ReleaseSmall", mini / "cache")
                for mode, path in (("ReleaseFast", folder), ("ReleaseSmall", mini)):
                    binary = path / "app"
                    run_app(binary, rounds, seed, 1, expected)
                    rows.writerow([case, policy, mode, binary.stat().st_size, text_bytes(binary), code_id(binary)])
                stream.flush()


def summarize(out, cases, counts):
    tables = {name: read_rows(out / (name + ".csv")) for name in ["cold", "warm", "runtime", "sizes", "bodies"]}
    results = []
    for case in cases:
        for policy in POLICIES:
            data = {name: [r for r in rows if (r["case"], r["policy"]) == (case, policy)
                           and int(r.get("trial", 0)) >= 0] for name, rows in tables.items()}
            for name, n in counts.items():
                if sorted(int(r["trial"]) for r in data[name]) != list(range(n)):
                    raise RuntimeError(f"missing or duplicate trial {case}/{policy}/{name}")

            def values(table, field):
                return [float(r[field]) for r in data[table]]

            row, = data["bodies"]
            row = {k: v for k, v in row.items() if k != "features"}
            for field in ("kzig_ms", "zig_ms", "link_strip_ms", "total_ms"):
                row[field] = statistics.median(values("cold", field))
            totals = values("cold", "total_ms")
            row.update(total_min_ms=min(totals), total_max_ms=max(totals))
            for table, field, key in [("warm", "kzig_ms", "warm_ms"), ("runtime", "ns_op", "ns_op")]:
                points = values(table, field)
                lo, med, hi = statistics.quantiles(points, n=4, method="inclusive")
                row.update({key: round(med, 4), key + "_q1": round(lo, 4), key + "_q3": round(hi, 4)})
            row["zig_B"] = data["cold"][0]["zig_B"]
            size = {x["mode"]: x for x in data["sizes"]}
            fast, small = size["ReleaseFast"], size["ReleaseSmall"]
            for field in ("file_B", "text_B"):
                if any(r[field] != fast[field] for r in data["cold"]):
                    raise RuntimeError(f"file changed since cold trial: {case}/{policy}")
                row[field] = fast[field]
                row["small_" + field] = small[field]
            results.append(row)
    with (out / "summary.csv").open("w", newline="") as stream:
        writer = csv.DictWriter(stream, results[0].keys(), lineterminator="\n")
        writer.writeheader()
        writer.writerows(results)


def metadata(out, cases, counts):
    jars = sorted((KZIG.parent.parent / "lib").glob("*.jar"))
    cpu = platform.processor()
    if platform.system() == "Darwin":
        result = subprocess.run(["sysctl", "-n", "machdep.cpu.brand_string"], text=True, capture_output=True)
        cpu = result.stdout.strip() or cpu
    env = dict(os=platform.platform(), cpu=cpu, arch=platform.machine(), java_opts=os.environ["JAVA_OPTS"],
               java=subprocess.check_output([java_tool("java"), "-version"], stderr=subprocess.STDOUT, text=True).splitlines()[0],
               zig=command([ZIG, "version"], out)[0].strip(), cc=command([CC, "--version"], out)[0].splitlines()[0],
               kzig=command([KZIG, "--version"], out)[0].strip(), cases=cases, samples=counts, calls_per_entry=BATCH,
               jars={f.name: digest(f) for f in jars})
    (out / "environment.json").write_text(json.dumps(env, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--quick", action="store_true", help="short validation, not for comparing timings")
    parser.add_argument("--output", type=Path, help="new directory for executables, index and CSVs")
    args = parser.parse_args()
    OUT.mkdir(exist_ok=True, parents=True)
    if args.output:
        out = args.output.resolve()
        out.mkdir(parents=True)
    else:
        out = Path(tempfile.mkdtemp(dir=OUT, prefix="run-"))
    print(out, flush=True)
    os.environ["JAVA_OPTS"] = "-Xmx640m"
    if platform.system() == "Darwin":
        os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))
    cases = ["small1", "mixed16", "virtual16"] if args.quick else list(CASES)
    counts = dict(cold=1, warm=3, runtime=3) if args.quick else dict(cold=3, warm=9, runtime=15)
    metadata(out, cases, counts)
    cold(out, [c for c in cases if c in PRIMARY], counts["cold"])
    cold(out, [c for c in cases if c in EXTRA], counts["cold"], append=True)
    warm(out, cases, counts["warm"], warmups=2 if args.quick else 12)
    inspect(out, cases)
    sizes(out, cases)
    runtime(out, cases, counts["runtime"])
    summarize(out, cases, counts)
    print((out / "summary.csv").read_text())


if __name__ == "__main__":
    main()
