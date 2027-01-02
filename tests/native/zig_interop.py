"""Execute the same Kotlin/Zig program from source, a saved tree and a one-step build."""
import json
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
KZIG = Path(os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")).resolve()
ZIG = os.environ.get("ZIG", "zig")


def run(*args):
    return subprocess.run(args, cwd=ROOT, check=True, text=True, stdout=subprocess.PIPE, timeout=180).stdout


def main():
    parent = ROOT / "build/zig-interop"
    parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=parent, prefix="mixed sources ") as tmp:
        out = Path(tmp)
        src = out / "src"
        src.mkdir()
        (src / "digits.zig").write_text("pub fn tens(a: i32) i32 { return a * 10; }\n")
        (src / "calls.zig").write_text("""
const std = @import("std");
const digits = @import("digits.zig");
var counter: i32 = 0;
pub fn reset() void { counter = 0; }
pub fn next() i32 { counter += 1; return counter; }
pub fn append(a: i32, b: i32) i32 { return digits.tens(a) + b; }
pub fn all(
    a: i8, b: i16, c: i32, d: i64, e: u8, f: u16, g: u32, h: u64, i: f32, j: f64, k: bool,
) bool {
    return a == -1 and b == 2 and c == 3 and d == 4 and e == 5 and f == 6 and
        g == 7 and h == 8 and i == 9 and j == 10 and k;
}
pub fn atan(y: f64, x: f64) f64 { return std.math.atan2(y, x); }
""")
        (src / "Smoke.kt").write_text("""
import zig.calls.*
import zig.std.math.pow
import kotlin.math.sqrt
fun main() {
    reset()
    println(append(next(), next()))
    println(append(b = next(), a = next()))
    println(all(-1, 2, 3, 4L, 5u, 6u, 7u, 8uL, 9.0f, 10.0, true))
    println(atan(0.0, 1.0))
    println(pow(2.0, 3.0))
    println(sqrt(81.0))
    println(42.countOneBits())
}
""")
        expected = "12\n43\ntrue\n0.0\n8.0\n9.0\n3\n"
        exe = out / "run"
        run(KZIG, "build-exe", src, "--sdk=std", "-o", exe)
        assert run(exe) == expected
        assert not list(out.glob("*.zig")), "native build leaked a Zig module"

        source = out / "source/app.zig"
        tree = out / "direct/app.kza"
        run(KZIG, "compile", src, "--sdk=std", "--emit-index", "--zig-backend=ast", "-o", source,
            "--next", src / "Smoke.kt", src / "calls.zig", src / "digits.zig", "--sdk=std",
            "--zig-backend=direct", "-o", tree)
        assert source.with_suffix(".kzast").read_bytes().split(b"\n\n", 1)[1] == source.read_bytes()
        sdk = json.loads(source.with_suffix(".kzig.json").read_text())["sdkBindings"]
        for name in ("zig.builtin.popCount", "zig.builtin.sqrt"):
            assert any(item["signature"].startswith(name + "(") for item in sdk), name
        # Both published outputs must be usable independently of the original files.
        src.rename(out / "moved")
        run(ZIG, "build-exe", source, "-O", "ReleaseFast", f"-femit-bin={exe}")
        assert run(exe) == expected
        run(KZIG, "build-exe", tree, "-o", exe)
        assert run(exe) == expected
        print("PASS Zig scalar imports, evaluation order, SDK, source, AST and direct builds")

        buffers = ROOT / "tests/native/zig-storage"
        storage = out / "storage/app.zig"
        opts = [buffers, "--sdk=std", "--gc-stress", "--cache", out / "storage-cache"]
        run(KZIG, "compile", *opts, "--emit-index", "-o", storage)
        sdk = json.loads(storage.with_suffix(".kzig.json").read_text())["sdkBindings"]
        assert any(item["signature"].startswith("zig.utf16.range(") for item in sdk)
        expected = ("9 4 3 6 true 12 true ab AB 6 -1 6 42 255 -2 -5 -6 yz 7 "
                    "true 99 -7 -8 -9 -10 true true -11 true 2.5 0 4 13 26 -12 bc -13 7").split()
        run(ZIG, "build-exe", storage, "-O", "Debug", f"-femit-bin={exe}")
        assert run(exe).splitlines() == expected
        run(KZIG, "build-exe", *opts, "-O", "ReleaseFast", "-o", exe)
        assert run(exe).splitlines() == expected
        print("PASS Zig array, pointer, slice and UTF-8/16 transfers, GC pressure and checked failures")
        run(KZIG, "build-exe", ROOT / "examples/zig-storage", "-o", exe)
        assert run(exe).splitlines() == ["42", "21", "12", "你好"]
        print("PASS array element pointer and native slice lengths")

        types = ROOT / "tests/native/zig-types"
        typed_source = out / "types/app.zig"
        expected = ("7 9 9 91 1 low 8 12 12 16 13 42 24 high 12.5 42 8 27 6 -1 "
                    "39 41 12.5 5 hé ok 9 6 44 1 66 40 28 1 33").split()
        options = [types, "--sdk=std", "--gc-stress", "--cache", out / "types-cache"]
        run(KZIG, "compile", *options, "--zig-backend=ast", "-o", typed_source)
        run(ZIG, "build-exe", typed_source, "-O", "Debug", f"-femit-bin={exe}")
        assert run(exe).splitlines() == expected
        run(KZIG, "build-exe", *options, "-O", "ReleaseFast", "-o", exe)
        assert run(exe).splitlines() == expected
        print("PASS native structs, enum tags, methods, generic functions and comptime parameters")

        aggregates = ROOT / "tests/native/zig-aggregates"
        source = out / "aggregate/app.zig"
        expected = ("253 false -1 other done true 41 41 9 45 41 b 253 45 0 46 21 10 42 -1 11 "
                    "57 57 12 42 -2 12 5 13 59 10 2 -3 2 -5 -33 -2 -1 253 done -4 9 59 -5 12 "
                    "42 64 12").split()
        options = [aggregates, "--sdk=std", "--gc-stress", "--cache", out / "aggregate-cache"]
        run(KZIG, "compile", *options, "--zig-backend=ast", "--emit-index", "-o", source)
        run(ZIG, "build-exe", source, "-O", "Debug", f"-femit-bin={exe}")
        assert run(exe).splitlines() == expected
        run(KZIG, "build-exe", *options, "-O", "ReleaseFast", "-o", exe)
        assert run(exe).splitlines() == expected
        print("PASS record buffers, cyclic borrows, writeback checks, GC and non-exhaustive enums")


if __name__ == "__main__":
    main()
