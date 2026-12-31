"""Optional direct-vs-source oracle, using existing test outputs only."""
import argparse
import csv
import io
from pathlib import Path
import subprocess

from run import ROOT, ZIG

BUILD = ROOT / "build"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tree-root", type=Path, help="alternate location of pre-observer native-ast and ast-corpus trees")
    parser.add_argument("--inspection-root", type=Path, help="standalone source and .kzast pairs in apps/ and sdk/")
    args = parser.parse_args()
    output = BUILD / "direct-compare"
    output.mkdir(parents=True, exist_ok=True)
    bridge = ROOT / "compiler/backend/zig/src/main/zig/AstBridge.zig"
    tool = output / "compare"
    subprocess.run([ZIG, "build-exe", "-j2", "--dep", "bridge",
                    "-Mroot=" + str(Path(__file__).with_suffix(".zig").resolve()), "-Mbridge=" + str(bridge),
                    "-femit-bin=" + str(tool)], cwd=ROOT, check=True)
    reports = []
    for suite, folder in (("native-ast", "native-direct"), ("ast-corpus", "direct-corpus")):
        lane = "apps" if suite == "native-ast" else "sdk"
        reference = args.inspection_root / lane if args.inspection_root else BUILD / suite / "source"
        inspections = reference if args.inspection_root else BUILD / suite / "trees"
        trees = args.tree_root / suite if args.tree_root else BUILD / folder
        files = sorted(trees.glob("*.kza"))
        if not files or not reference.is_dir():
            raise SystemExit(f"Need direct inputs from {trees} and baseline outputs in {reference}")
        pairs = []
        for file in files:
            before_hooks = trees / "unmodified" / file.name
            tree = before_hooks if before_hooks.is_file() else file
            for suffix in (".h", ".kzig.json"):
                side = trees / file.with_suffix(suffix).name
                if (suffix == ".h" or side.exists()) and side.read_bytes() != (reference / side.name).read_bytes():
                    raise AssertionError(f"{suite}/{side.name} differs")
            snapshot = (inspections / file.with_suffix(".kzast").name).read_bytes()
            header, source = snapshot.split(b"\n\n", 1)
            baseline = reference / file.with_suffix(".zig").name
            if source != baseline.read_bytes():
                raise AssertionError(f"inspection text differs: {baseline}")
            root = header.splitlines()[-1].split()
            if root[0] != b"root":
                raise ValueError("regenerate the inspection tree with the current compiler")
            pairs.extend([tree, baseline, root[1].decode()])
        result = subprocess.run([tool, *pairs], cwd=ROOT, capture_output=True, text=True, timeout=300)
        if result.returncode:
            raise RuntimeError(result.stderr[-1500:])
        rows = list(csv.DictReader(io.StringIO(result.stderr)))
        if [r["program"] for r in rows] != [f.stem for f in files]:
            raise AssertionError(f"missing result in {suite}")
        reports.extend({"suite": folder, **r} for r in rows)
    with (output / "results.csv").open("w", newline="") as file:
        writer = csv.DictWriter(file, fieldnames=reports[0].keys(), lineterminator="\n")
        writer.writeheader()
        writer.writerows(reports)
    print("PASS", len(reports), "token streams, ZIR tag sequences and string tables")


if __name__ == "__main__":
    main()
