"""Measure precompilation using the actual runtime keys from both direct lanes."""
import csv
import os
from pathlib import Path
import re
import subprocess
import tempfile

from runtime_cache import ROOT, KZIG, isolated_environment


def check(trees, work):
    env = isolated_environment(work)
    seen = {}
    results = []
    for phase in ("cold", "warm"):
        for tree in trees:
            with tree.open() as stream:
                version, key = stream.readline().strip().split()
            if version != "kzig-ast-v3":
                raise ValueError(f"stale tree {tree}")
            if phase == "cold":
                command = [KZIG, "precompile-runtime", tree]
            else:
                # A hit in the precompiler alone would not prove that importing
                # the module during a real application build avoids parsing.
                targets = {"uefi": "x86_64-uefi-none", "bare": "aarch64-freestanding-none"}
                target = ["--target", targets[tree.stem]] if tree.stem in targets else []
                command = [KZIG, "emit-bc", tree, *target, "--runtime-stats", "-O", "ReleaseSmall",
                           "-o", work / "application.bc"]
            proc = subprocess.run(command, cwd=ROOT, env=env,
                                  capture_output=True, text=True, timeout=90)
            if proc.returncode != 0:
                raise RuntimeError(f"{tree}: {proc.stderr[:1200]}")
            if phase == "warm":
                with (work / "application.bc").open("rb") as bitcode:
                    if bitcode.read(4) not in (b"BC\xc0\xde", b"\xde\xc0\x17\x0b"):
                        raise AssertionError("no bitcode for " + tree.stem)
            log = proc.stderr
            bundle = re.findall(r"^kzig-runtime module (\S+)$", log, re.M)
            if len(bundle) != 1:
                raise AssertionError(log)
            events = re.findall(r"^kzig-runtime (parse|zir-hit) ([a-f0-9]+)$", log, re.M)
            module = bundle[0]
            size = 0
            if module == "none":
                if events or key[3:]:
                    raise AssertionError(log)
                action = "none"
            else:
                if len(events) != 1:
                    raise AssertionError(log)
                action, digest = events[0]
                zir = next(p for p in (work / "local/z" / digest, work / "global/z" / digest) if p.is_file())
                size = zir.stat().st_size
                stamp = digest, size, zir.stat().st_mtime_ns
                expected = "zir-hit" if module in seen else "parse"
                if action != expected or not size or seen.setdefault(module, stamp) != stamp:
                    raise AssertionError(f"{tree}: {log}")
            results.append(dict(phase=phase, suite=tree.parent.name, program=tree.stem,
                                profile=key, bundle=module, action=action, zir_bytes=size))
        print(phase, {action: sum(r["phase"] == phase and r["action"] == action for r in results)
                      for action in ("parse", "zir-hit", "none")}, flush=True)
    out = ROOT / "build/direct-compare"
    out.mkdir(parents=True, exist_ok=True)
    with (out / "runtime.csv").open("w", newline="") as f:
        rows = csv.DictWriter(f, fieldnames=results[0].keys(), lineterminator="\n")
        rows.writeheader()
        rows.writerows(results)


if __name__ == "__main__":
    inputs = []
    for suite in ("native-direct", "direct-corpus"):
        files = sorted((ROOT / "build" / suite).glob("*.kza"))
        if not files:
            raise SystemExit("run both direct verification lanes first")
        inputs.extend(files)
    with tempfile.TemporaryDirectory(prefix="kzig-runtime-matrix-") as folder:
        check(inputs, Path(folder))
