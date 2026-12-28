"""Compare deep graph preparation with two small explicit inputs."""
import os
import re
from pathlib import Path
import platform
import subprocess

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/snapshot-bench"
OUT.mkdir(parents=True, exist_ok=True)
KZIG = os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")
ZIG = os.environ.get("ZIG", "zig")
CC = os.environ.get("CC", "cc")
if platform.system() == "Darwin":
    os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))


def run(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True, timeout=120)


code = OUT / "snapshot.zig"
run(KZIG, "compile", "tests/bench/Snapshot.kt", "--emit-header", "-o", code)
text = code.read_text()
pattern = r"const inline_capacity = \d+;"
if len(re.findall(pattern, text)) != 1:
    raise RuntimeError("expected one snapshot stack capacity")
with (OUT / "results.csv").open("w") as output:
    for capacity in [0, 8, 16, 32, 64]:
        candidate = OUT / f"copy-{capacity}.zig"
        candidate.write_text(re.sub(pattern, f"const inline_capacity = {capacity};", text))
        obj = candidate.with_suffix(".o")
        run(ZIG, "build-obj", candidate, "-O", "ReleaseFast", f"-femit-bin={obj}")
        run(CC, "-std=c11", "-Wall", "-Wextra", "-Werror", "-O3", "-I", OUT, "tests/bench/snapshot.c",
            obj, "-o", OUT / "bench")
        header, *rows = run(OUT / "bench").splitlines()
        if not capacity:
            print("inline," + header, file=output)
        print(f"inline={capacity} graph ns", [line.split(",")[-1] for line in rows if ",graph," in line])
        for row in rows:
            print(f"{capacity},{row}", file=output)
        output.flush()
