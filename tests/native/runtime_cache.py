"""Exercise Zig's on-disk ZIR cache in isolation and verify actual parse decisions."""
import os
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "tests/testData/inputs"
KZIG = Path(os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")).resolve()


def isolated_environment(work):
    home = Path(os.getenv("KZIG_TOOLCHAIN_HOME", ROOT / ".kzig"))
    install = home / "toolchains/kzig-0.17.1"
    zig = shutil.which(os.getenv("ZIG", "zig")) or (install / "zig.path").read_text().strip()
    driver = os.getenv("KZIG_DRIVER", install / ("kzig-driver.exe" if os.name == "nt" else "kzig-driver"))
    env = dict(os.environ, KZIG_TOOLCHAIN_HOME=str(work), KZIG_DRIVER=str(driver),
               ZIG=str(zig), ZIG_LOCAL_CACHE_DIR=str(work / "local"), ZIG_GLOBAL_CACHE_DIR=str(work / "global"))
    if "ZIG_LIB_DIR" not in env and (install / "lib.path").is_file():
        env["ZIG_LIB_DIR"] = (install / "lib.path").read_text().strip()
    return env


def exercise(work):
    env = isolated_environment(work)

    def run(*args, fail=False):
        p = subprocess.run([KZIG, *args], cwd=ROOT, env=env, timeout=180, capture_output=True, text=True)
        if bool(p.returncode) != fail:
            raise AssertionError(f"{args} exit {p.returncode}\n{p.stderr[:1600]}")
        return p.stderr

    def tree(name):
        return work / (name + ".kza")

    def decision(log, expected):
        module = re.findall(r"^kzig-runtime module (\S+)$", log, re.M)
        events = re.findall(r"^kzig-runtime (parse|zir-hit) ([a-f0-9]+)$", log, re.M)
        if len(module) != 1 or [e[0] for e in events] != [expected]:
            raise AssertionError(log[:1000])
        return module[0], events[0][1]

    def build(name, expect):
        return decision(run("build-obj", tree(name), "--runtime-stats", "-O", "ReleaseFast",
                            "-o", work / (name + ".o")), expect)

    jobs = []
    for name, source, flags in (("math", "Flow", []), ("scalar", "Scalars", []),
                                ("st", "Flow", ["--single-threaded"]), ("none", "Sample", [])):
        if jobs:
            jobs.append("--next")
        jobs.extend([DATA / (source + ".kt"), *flags, "--zig-backend=direct", "-o", tree(name)])
    run("compile", *jobs)
    if run("precompile-runtime", tree("none")).strip() != "kzig-runtime module none":
        raise AssertionError("runtime-free tree imported a module")
    first = decision(run("precompile-runtime", tree("math")), "parse")
    zir = next(path for path in (work / "local/z" / first[1], work / "global/z" / first[1]) if path.is_file())
    original = zir.read_bytes()
    stamp = zir.stat().st_mtime_ns
    if not original or build("math", "zir-hit") != first or build("scalar", "zir-hit") != first:
        raise AssertionError("two applications must share a precompiled Runtime")
    if zir.read_bytes() != original or zir.stat().st_mtime_ns != stamp:
        raise AssertionError("hit unexpectedly rewrote ZIR")
    print("PASS precompile and two cross-application ZIR hits", len(original), "bytes")
    # Both processes target the same previously unseen single-threaded bundle.
    with ThreadPoolExecutor(max_workers=2) as pool:
        logs = list(pool.map(lambda _: run("precompile-runtime", tree("st")), range(2)))
    cold = [entry for entry in logs if "kzig-runtime parse " in entry]
    hot = [entry for entry in logs if "kzig-runtime zir-hit " in entry]
    if len(cold) != 1 or len(hot) != 1:
        raise AssertionError(logs)
    other = decision(cold[0], "parse")
    if (other[0] == first[0] or other[1] == first[1] or decision(hot[0], "zir-hit") != other or
            build("st", "zir-hit") != other):
        raise AssertionError("TLS change did not separate Runtime bundles")
    print("PASS TLS invalidation and concurrent cold publication")
    # Damage only this fixture's private cache. No shared toolchain files are touched.
    zir.write_bytes(b"")
    if build("math", "parse") != first or not zir.stat().st_size or build("scalar", "zir-hit") != first:
        raise AssertionError("empty ZIR did not rebuild and become reusable")
    source = next((work / "runtime").glob(f"*/{first[0]}/kzig_runtime.zig"))
    good = source.read_bytes()
    source.write_bytes(b"broken runtime")
    if build("math", "parse") != first or source.read_bytes() != good:
        raise AssertionError("failed to repair corrupt Runtime source")
    print("PASS truncated ZIR and damaged Runtime rebuilt")
    bad = tree("invalid")
    bad.write_bytes(tree("math").read_bytes().replace(b"\nbinary ", b"\nstatements ", 1))
    if "InvalidTag" not in run("build-obj", bad, "-o", work / "bad.o", fail=True):
        raise AssertionError("template input should fail without a parser fallback")
    print("PASS unknown template node rejected")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="kzig-rt-") as folder:
        exercise(Path(folder))
