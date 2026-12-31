"""Exercise the remaining indexed programs from the direct and SDK lanes.

Use after checkZigDirect and ast_corpus.py --zig-direct with the standard fixture
sets. Only the reference JVM results are needed, not the corresponding Zig files.
"""
import importlib.util
from pathlib import Path
import subprocess
import sys

from run import ROOT, KZIG, CC
sys.path.insert(0, str(ROOT / "tests/bench"))
from physical import inputs
from partial import expected

NATIVE = ROOT / "build/native-direct"
CORPUS = ROOT / "build/direct-corpus"
DEST = ROOT / "build/direct-extra"
DIFF = ROOT / "build/differential"


def execute(*args):
    result = subprocess.run(args, cwd=ROOT, capture_output=True, timeout=240)
    if result.returncode:
        raise RuntimeError(f"{args} exited {result.returncode}\n{result.stderr.decode(errors='replace')[:2000]}")
    return result.stdout


def artifact(folder, name, exe=False):
    output = DEST / (name if exe else name + ".o")
    execute(KZIG, "build-exe" if exe else "build-obj", folder / (name + ".kza"), "-O", "ReleaseFast", "-o", output)
    return output


def main():
    DEST.mkdir(exist_ok=True, parents=True)
    for case in inputs():
        obj = artifact(CORPUS, case)
        header = (CORPUS / (case + ".h")).read_bytes()
        (DEST / "bench.h").write_bytes(header)
        binary = DEST / case
        flags = ["-DKZIG_CHAIN"] if case == "chain16" else []
        execute(CC, "-std=c11", "-O2", "-I", DEST, *flags, f"-DHAS_ERROR={int(b'kzig_last_error' in header)}",
                ROOT / "tests/bench/generics.c", obj, "-o", binary)
        for seed, rounds in ((0, 0), (17, 3), (0xffffffff, 13)):
            result = execute(binary, str(rounds), "1", str(seed)).split()
            if int(result[0]) != expected(case, seed, rounds):
                raise AssertionError(f"checksum mismatch {case} {seed} {rounds}")
        print("PASS", case)
    spec = importlib.util.spec_from_file_location("differential", ROOT / "tests/differential/run.py")
    differential = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(differential)
    for name in ("Data", "Enums", "Erased", "ErasedText", "GraphWalk", "Inline", "Messages", "Optional",
                 "Parse", "TypeArguments"):
        exe = artifact(NATIVE, "extra-" + name.lower(), exe=True)
        args = differential.parse_inputs(0x4B5A49) if name == "Parse" else []
        if execute(exe, *args) != (DIFF / (name + "-jvm.txt")).read_bytes():
            raise AssertionError("JVM differential mismatch " + name)
        print("PASS", name)
    if execute(artifact(NATIVE, "hosted", exe=True)).decode() != "Hello, kZig!\n20 + 22 = 42\n你好，世界 🌏\n":
        raise AssertionError("hosted SDK main")
    print("PASS hosted")
    exe = DEST / "placement"
    execute(CC, "-I", NATIVE, ROOT / "tests/bench/placement.c", artifact(NATIVE, "placement"), "-o", exe)
    execute(exe)
    print("PASS placement")
    caller = DEST / "caller.c"
    caller.write_text("""
#include "core.h"
#include "extra-arithmetic.h"
#include "unicode.h"
int main(void) {
    if (mix(1, 1) != 2 || affine(44, 30) != 42) return 1;
    if (calc(30, 6) != 42 || calc(-3, 4) != -7) return 2;
    return 0;
}
""")
    objects = [artifact(NATIVE, case) for case in ("core", "extra-arithmetic", "unicode")]
    execute(CC, "-I", NATIVE, caller, *objects, "-o", DEST / "caller")
    execute(DEST / "caller")
    print("PASS core, arithmetic, unicode")


if __name__ == "__main__":
    main()
