"""Compare compiler outputs, then run the native suite using the Zig AST renderer."""
import difflib
from itertools import islice
import json
from pathlib import Path
import subprocess


def check_trees(root, build, zig, jobs, compile_jobs):
    bridge = build / "ast-bridge"
    adapter = root / "compiler/backend/zig/src/main/zig/AstBridge.zig"
    subprocess.run([zig, "build-exe", adapter, f"-femit-bin={bridge}"], check=True, cwd=root)
    trees, source = build / "trees", build / "source"
    programs = []
    batch = []
    for job in jobs:
        out = Path(job[-1])
        if job[-2] != "-o":
            raise ValueError("expected a final -o path")
        programs.append((out, "--emit-index" in job))
        for backend, folder in (("source", source), ("ast", trees)):
            batch.append([*job[:-2], "--zig-backend=" + backend, "-o", folder / out.name])
    compile_jobs(batch)

    stats = {}
    for out, index in programs:
        reference = source / out.name
        emitted = trees / out.name
        for suffix in (".zig", ".h", ".kzig.json") if index else (".zig", ".h"):
            a, b = reference.with_suffix(suffix), emitted.with_suffix(suffix)
            if a.read_bytes() != b.read_bytes():
                delta = difflib.unified_diff(a.read_text().splitlines(), b.read_text().splitlines(), str(a), str(b))
                raise AssertionError("\n".join(islice(delta, 60)))
            if suffix != ".zig":
                out.with_suffix(suffix).write_bytes(b.read_bytes())
        artifact = emitted.with_suffix(".kzast")
        if artifact.read_bytes().split(b"\n\n", 1)[1] != reference.read_bytes():
            raise AssertionError("AST source buffer differs for " + out.name)
        replay = subprocess.run([bridge, artifact, "--verify"], capture_output=True, timeout=90)
        if replay.returncode:
            raise RuntimeError(f"{artifact}\n{replay.stderr.decode()}")
        out.write_bytes(replay.stdout)
        stats[out.stem] = dict((k, int(v)) for k, v in
                               (part.split("=") for part in replay.stderr.decode().split()))
        print("TREE", out.stem, replay.stderr.decode().strip())
    for name in ("sample", "modules", "core", "unicode"):
        if name in stats and stats[name]["runtime_tokens"]:
            raise AssertionError("unexpected template import in " + name)
    for name, row in stats.items():
        plan = (trees / (name + ".kzast")).read_bytes().split(b"\n\n", 1)[0]
        nodes = plan.splitlines()[1:]
        if len(nodes) != row["direct"] or not nodes[-1].startswith(b"root "):
            raise AssertionError("incomplete application tree for " + name)
        if any(line.split()[0] in (b"expression", b"statements") for line in nodes):
            raise AssertionError("source fragment in " + name)
    if "sample" in stats:
        # The token backing buffer stays valid Zig in both cases. The adapter must
        # reject incoherent node data instead of quietly falling back to parsing it.
        sample = (trees / "sample.kzast").read_bytes()
        invalid = build / "invalid.kzast"
        for before, after in ((b"kzig-ast-v1", b"kzig-ast-v0"), (b"\nbinary ", b"\nprefix ")):
            invalid.write_bytes(sample.replace(before, after, 1))
            bad = subprocess.run([bridge, invalid], capture_output=True, timeout=15)
            if bad.returncode <= 0 or bad.stdout:
                raise AssertionError("expected a controlled AST rejection")
    (build / "trees.json").write_text(json.dumps(stats, indent=2) + "\n")


def extra_jobs(root, build):
    data = root / "tests/testData/inputs"
    jobs = []

    def add(name, *args):
        jobs.append([*args, "--emit-index", "--emit-header", "-o", build / (name + ".zig")])

    for name in ("Arithmetic", "Data", "Enums", "Erased", "ErasedText", "GraphWalk", "Inline",
                 "Messages", "Optional", "Parse", "TypeArguments"):
        add("extra-" + name.lower(), data / (name + ".kt"), "--gc-stress")
    add("partial", data / "Partial.kt", "--partial-specialization")
    add("placement", data / "Placement.kt", "--optimize-temporaries")
    add("core", "examples/core", "--sdk=core", "--no-runtime")
    unicode_case = build / "计算🌏.kt"
    unicode_case.write_text("""
        import kzig.CExport
        @CExport fun calc(`i32`: Int, `fn`: Int): Int {
            var x = `i32`
            for (i in 3 downTo 0) { if (x < 0) continue; x = x + i }
            return if (x > 0) x + `fn` else x - `fn`
        }
    """, encoding="utf-8")
    add("unicode", unicode_case)
    add("hosted", "examples/hello", "--sdk=std")
    add("uefi", "examples/uefi", "--target=x86_64-uefi-none", "--no-runtime", "--nostd",
        "--no-gc", "--no-exceptions", "--single-threaded")
    add("bare", "tests/platform/sdk-core/isolated", "tests/platform/sdk-core/freestanding", "--sdk=core",
        "--target=aarch64-freestanding-none", "--no-gc", "--single-threaded")
    return jobs


def report():
    """Combine both runs. Distinguish Runtime prefix tokens from application syntax."""
    import csv
    import sys

    writer = csv.writer(sys.stdout, lineterminator="\n")
    writer.writerow(("suite", "program", "declarations", "direct_events", "runtime_tokens",
                     "tokens", "zir_instructions", "declaration_bytes", "source_bytes", "tree_bytes"))
    for suite in ("native-ast", "ast-corpus"):
        folder = Path(__file__).resolve().parents[2] / "build" / suite
        stats = json.loads((folder / "trees.json").read_text())
        for name, row in sorted(stats.items()):
            wire = (folder / "trees" / (name + ".kzast")).read_bytes()
            plan, source = wire.split(b"\n\n", 1)
            declarations = declaration_bytes = 0
            events = plan.decode("ascii").splitlines()[1:]
            for line in events:
                tag, start, _, end, _ = line.split()
                if tag in ("function", "prototype"):
                    declarations += 1
                    declaration_bytes += int(end) - int(start)
            if (len(events) != row["direct"] or
                    source != (folder / "source" / (name + ".zig")).read_bytes()):
                raise ValueError(f"stale AST measurements for {name}")
            writer.writerow((suite, name, declarations, row["direct"], row["runtime_tokens"],
                             row["tokens"], row["zir"], declaration_bytes, len(source), len(wire)))


if __name__ == "__main__":
    report()
