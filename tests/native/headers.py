#!/usr/bin/env python3
"""Check the generated C ABI after a native run. Sanitizers instrument the C callers only."""
from pathlib import Path
import argparse
import json
import os
import platform
import subprocess

ROOT = Path(__file__).resolve().parents[2]
REPORT = ROOT / "build/reports/kzig"
CC = os.getenv("CC", "cc")
CXX = os.getenv("CXX", "c++")
SANITIZE = ("shared", "sharedvalues", "objectmodel", "flat", "sharing", "handleviews", "weak", "atomics", "monitors", "buffers",
            "manualobject", "manualpaths", "pointers", "locations", "snapshot", "nullableroots",
            "trace", "scopetargets")


def run(*cmd, content=None):
    proc = subprocess.run(cmd, cwd=ROOT, input=content, capture_output=True, text=True, timeout=60)
    if proc.returncode or "runtime error:" in proc.stderr or "AddressSanitizer:" in proc.stderr:
        raise RuntimeError(f"{cmd} failed with {proc.returncode}\n{proc.stdout}\n{proc.stderr}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--stress", action="store_true", help="use the completed GC stress build")
    parser.add_argument("--direct", action="store_true", help="use the standalone driver's completed build")
    parser.add_argument("--sanitize", action="store_true", help="instrument C callers with ASan and UBSan")
    options = parser.parse_args()
    suffix = ("-stress" if options.stress else "") + ("-direct" if options.direct else "")
    src = ROOT / "build" / ("native" + suffix)
    if platform.system() == "Darwin":
        os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))
    tests = json.loads((src / "results.json").read_text())
    names = set(tests["programs"]["ReleaseFast"])
    names.difference_update(("static", "object", "dynamic"))
    names.update(("sample", "modules"))
    result = {"stress": options.stress, "headers": sorted(names)}
    for standard, cc, lang in (("c11", CC, "c"), ("c++20", CXX, "c++")):
        for name in sorted(names):
            include = f'#include "{name}.h"\n'
            run(cc, "-x", lang, "-std=" + standard, "-fsyntax-only", "-pedantic-errors", "-Wall", "-Wextra",
                "-Werror", "-I", src, "-", content=include * 2)
        print(f"PASS {standard}, {len(names)} headers included twice")
        result[standard] = len(names)
    if options.sanitize:
        out = ROOT / "build" / ("abi-check" + suffix)
        out.mkdir(exist_ok=True, parents=True)
        for name in SANITIZE:
            obj = src / "ReleaseFast" / (name + ".o")
            run(CC, "-fsanitize=address,undefined", "-fno-sanitize-recover=all", "-g", "-O1", "-std=c11",
                "-pthread", *(["-DKZIG_STRESS"] if options.stress else []), "-I", src,
                f"tests/native/{name}.c", obj, "-o", out / name)
            run(out / name)
            print("PASS instrumented C caller", name)
        result["instrumented_callers"] = SANITIZE
    REPORT.mkdir(exist_ok=True, parents=True)
    filename = "headers" + suffix + ".json"
    (REPORT / filename).write_text(json.dumps(result, indent=2) + "\n")


if __name__ == "__main__":
    main()
