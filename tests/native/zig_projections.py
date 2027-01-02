"""Exercise the ABI, the Zig-native view and both directions of package import."""
from pathlib import Path
import os
import subprocess
import sys
import platform
import tempfile

ROOT = Path(__file__).resolve().parents[2]
KZIG = Path(os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")).resolve()
ZIG = os.environ.get("ZIG", "zig")
CC = os.environ.get("CC", "cc")


def run(*args):
    return subprocess.run(args, cwd=ROOT, check=True, stdout=subprocess.PIPE,
                          text=True, timeout=240).stdout


def main():
    if sys.platform == "darwin":
        os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))
    work = ROOT / "build/zig-interop"
    work.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=work, prefix="native types ") as tmp:
        out = Path(tmp)
        exe = out / "run"
        bare = ["--sdk=none", "--no-runtime", "--no-gc", "--no-exceptions"]
        ptr = ROOT / "tests/native/zig-abi"
        run(KZIG, "build-obj", ptr, *bare, "--emit-header", "-o", out / "ptr.o")
        run(CC, "-std=c11", "-Wall", "-Werror", "-I", out, ptr / "check.c", out / "ptr.o", "-o", exe)
        run(exe)
        print("PASS C pointer identity, const, nullable, double, inline arrays and sizeof")

        source = out / "program.zig"
        opts = [ROOT / "tests/native/zig-native", "--sdk=std", "--gc-stress", "--cache", out / "cache"]
        run(KZIG, "compile", *opts, "--zig-backend=ast", "--emit-index", "-o", source)
        expected = ("42 20 3 12 0 42 1.25 false true 10 42 true true 37 21 42 true 15 5 104 8 12 42 42 "
                    "true true 7 -7 true 123 -11 -12 72 17 42 42 -8 2.25 12 true 19 19 11 101 true -10 "
                    "5 42 -13 16 4 42 true 42 true true -1 3").split()
        run(ZIG, "build-exe", source, "-O", "Debug", f"-femit-bin={exe}")
        assert run(exe).splitlines() == expected
        run(KZIG, "build-exe", *opts, "-O", "ReleaseFast", "-o", exe)
        assert run(exe).splitlines() == expected
        print("PASS projected types, Zig error unions, sentinels, unions and native callbacks")

        for case, lines in [
            ("zig-closures", "42 16 42 42 42 42 42 17"),
            ("zig-persistent", "38 36 17 42 42 true 0"),
            ("zig-comptime", "42 42 7 42 42 42 8 4 42 42 3 42 true"),
        ]:
            opts = [ROOT / "tests/native" / case, "--sdk=std", "--gc-stress", "--cache", out / "cache"]
            run(KZIG, "compile", *opts, "--zig-backend=ast", "-o", source)
            run(ZIG, "build-exe", source, "-O", "Debug", f"-femit-bin={exe}")
            assert run(exe).splitlines() == lines.split()
            run(KZIG, "build-exe", *opts, "-O", "ReleaseFast", "-o", exe)
            assert run(exe).splitlines() == lines.split()
            print(f"PASS {case} in Debug and ReleaseFast")

        platform_api = out / "abi.zig"
        platform_api.write_text("""
pub const Word = if (@import("builtin").target.cpu.arch == .aarch64) i32 else i64;
pub fn echo(x: Word) Word { return x; }
""")
        probe = out / "Probe.kt"
        probe.write_text("import zig.native.abi.*\n@kzig.CExport fun pass(x: Word) = echo(x)")
        for arch, kind in [("aarch64", "i32"), ("x86_64", "i64")]:
            run(KZIG, "compile", probe, platform_api, *bare, "--target", f"{arch}-linux-musl",
                "--cache", out / "cache", "-o", source)
            assert f"export fn pass(x: {kind}) {kind}" in source.read_text()
        platform_api.write_text('pub const Word = @compileError("rejected by Zig");')
        failed = subprocess.run([KZIG, "compile", probe, platform_api, "-o", source], cwd=ROOT,
                                text=True, capture_output=True, timeout=120)
        assert failed.returncode and "rejected by Zig" in failed.stderr and "[INPUT]" in failed.stderr, failed
        print("PASS target-sensitive type computation and Zig diagnostics")

        lifetime = ROOT / "tests/native/zig-lifetime"
        run(KZIG, "compile", lifetime / "Api.kt", lifetime / "gates.zig", "--sdk=std", "--gc-stress",
            "--zig-export", "demo.lifetime", "-o", out / "lifetime.zig")
        caller = out / "check_lifetime.zig"
        caller.write_text((lifetime / "check.zig").read_text())
        for mode in ("Debug", "ReleaseFast"):
            run(ZIG, "build-exe", caller, "-O", mode, f"-femit-bin={exe}")
            run(exe)
        print("PASS persistent closures, thread exit, in-flight release and concurrent collection")

        dispatch = ROOT / "tests/native/zig-dispatch"
        selectors = ["--zig-specialize", "demo.calls.head=i32,bool",
                     "--zig-specialize", "demo.calls.head=f64,bool",
                     "--zig-specialize", "demo.calls.head=i32,i32"]
        run(KZIG, "compile", dispatch / "Api.kt", "--sdk=std", "--gc-stress",
            "--zig-export", "demo.calls", *selectors, "-o", out / "dispatch.zig")
        harness = out / "check_dispatch.zig"
        harness.write_text((dispatch / "check.zig").read_text())
        run(ZIG, "build-exe", harness, "-O", "Debug", f"-femit-bin={exe}")
        run(exe)
        for expression, reason in [
            ("api.ambiguous(1)", "ambiguous Kotlin overload"),
            ("api.select(@as(u16, 7))", "no matching Kotlin overload"),
            ("api.readCell(try api.Cell(bool).init(true))", "expected type"),
            ("api.Counter.init(.{ 1, 2 })", "no matching Kotlin overload"),
        ]:
            harness.write_text('const api = @import("dispatch.zig").kotlin.demo.calls;\n'
                               'pub fn main() !void { _ = ' + expression + '; }\n')
            bad = subprocess.run([ZIG, "build-exe", harness, "-fno-emit-bin"], cwd=ROOT,
                                 text=True, capture_output=True, timeout=120)
            assert bad.returncode and reason in bad.stderr, bad.stderr
        print("PASS secondary delegation, overload ranking, typed erased handles and negative diagnostics")

        combined = [dispatch / name for name in ("Api.kt", "Main.kt", "bridge.zig")]
        combined += ["--sdk=std", "--gc-stress", "--cache", out / "dispatch-cache"]
        expected_dispatch = ["42", "42", "12345", "42", "42"]
        run(KZIG, "compile", *combined, "--zig-backend=ast", "-o", source)
        run(ZIG, "build-exe", source, "-O", "Debug", f"-femit-bin={exe}")
        assert run(exe).splitlines() == expected_dispatch
        run(KZIG, "build-exe", *combined, "-O", "ReleaseFast", "-o", exe)
        assert run(exe).splitlines() == expected_dispatch
        run(KZIG, "build-exe", ROOT / "examples/zig-dispatch", "--sdk=std", "--gc-stress", "-o", exe)
        assert run(exe).strip() == "42"
        print("PASS mixed overloaded APIs, erased functions and secondary constructors in both backends")

        classes = ROOT / "tests/native/zig-kotlin"
        run(KZIG, "compile", classes / "Api.kt", "--sdk=std", "--gc-stress",
            "--zig-export", "demo.api", "--zig-specialize", "demo.api.first=i32,bool",
            "--zig-specialize", "demo.api.first=f64,i64", "-o", out / "api.zig")
        client = out / "check_api.zig"
        client.write_text((classes / "check.zig").read_text())
        run(ZIG, "build-exe", client, "-O", "Debug", f"-femit-bin={exe}")
        run(exe)
        client.write_text('const api = @import("api.zig").kotlin.demo.api;\n'
                          'pub fn main() void { _ = api.first(i64, bool, 42, true); }\n')
        bad = subprocess.run([ZIG, "build-exe", client, "-fno-emit-bin"], cwd=ROOT,
                             text=True, capture_output=True, timeout=120)
        assert bad.returncode and "no exported Kotlin specialization" in bad.stderr, bad.stderr
        print("PASS Kotlin constructors, accessors, method receivers, visibility and generic dispatch")

        mixed = [classes / name for name in ("Api.kt", "Main.kt", "bridge.zig")]
        options = [*mixed, "--sdk=std", "--gc-stress", "--cache", out / "export-cache"]
        source_cmd = [KZIG, "compile", *options, "--zig-backend=ast", "-o", source]
        run(*source_cmd)
        hot = subprocess.run(source_cmd, cwd=ROOT, check=True, capture_output=True, text=True, timeout=240)
        assert "cache hit:" in hot.stderr, hot.stderr
        run(ZIG, "build-exe", source, "-O", "Debug", f"-femit-bin={exe}")
        assert run(exe).splitlines() == ["20", "41", "42"]
        run(KZIG, "build-exe", *options, "-O", "ReleaseFast", "-o", exe)
        assert run(exe).splitlines() == ["20", "41", "42"]
        run(KZIG, "build-exe", ROOT / "examples/zig-kotlin", "--sdk=std", "-o", exe)
        assert run(exe).strip() == "42"
        print("PASS generic classes, member calls, package properties, hot KLIB and direct mixed builds")

        objects = ROOT / "tests/native/zig-handles"
        run(KZIG, "compile", objects / "Objects.kt", "--sdk=std", "--gc-stress",
            "--zig-export", "demo.objects", "-o", out / "objects.zig")
        check = out / "check.zig"
        check.write_text((objects / "check.zig").read_text())
        run(ZIG, "build-exe", check, "-O", "Debug", f"-femit-bin={exe}")
        run(exe)
        run(KZIG, "build-exe", objects / "Main.kt", objects / "Objects.kt", objects / "bridge.zig",
            "--sdk=std", "--gc-stress", "-O", "ReleaseFast", "-o", exe)
        assert run(exe).splitlines() == ["42", "40"]
        print("PASS managed exports, retained roots, thread isolation, stale handles and reentry")

        demo = ROOT / "examples/zig-native"
        run(KZIG, "build-exe", demo, "-o", exe)
        assert run(exe).strip() == "42"
        print("PASS Kotlin -> Zig -> Kotlin -> Zig in one build")

        library = out / "Math.kt"
        library.write_text("""
package acme.math
import zig.types.*
data class Point(val x: Int, val y: Int)
fun total(p: Point) = p.x + p.y
fun increment(p: Ptr<Int>) { p.value += 1 }
private fun secret() = 3
""")
        run(KZIG, "compile", library, "--zig-export", "acme.math", *bare, "-o", out / "lib.zig")
        caller = out / "caller.zig"
        caller.write_text("""
const math = @import("lib.zig").kotlin.acme.math;
pub fn main() void {
    var n = math.total(.{ .x = 39, .y = 2 });
    math.increment(&n);
    if (n != 42) @trap();
    if (@hasDecl(math, "secret")) @compileError("private name escaped");
}
""")
        run(ZIG, "build-exe", caller, f"-femit-bin={exe}")
        run(exe)
        print("PASS standalone Zig reader of a Kotlin package, without C exports")


if __name__ == "__main__":
    main()
