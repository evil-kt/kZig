#!/usr/bin/env python3
"""Compare common Kotlin programs on the JVM with executable code produced by kZig."""
import argparse
import hashlib
import os
from pathlib import Path
import platform
import random
import shutil
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
DEST = ROOT / "build/differential"
KZIG = Path(os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")).absolute()
ZIG = os.environ.get("ZIG", "zig")
CC = os.environ.get("CC", "cc")
JAVA = Path(os.environ["JAVA_HOME"]) / "bin" if os.environ.get("JAVA_HOME") else Path(shutil.which("java")).parent
if sys.platform == "darwin":
    os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", ".".join(platform.mac_ver()[0].split(".")[:2]))


def run(*args, data=None):
    result = subprocess.run(args, cwd=ROOT, input=data, text=True, capture_output=True, timeout=180)
    if result.returncode:
        raise RuntimeError(f"{args}: {result.returncode}\n{result.stdout}\n{result.stderr}")
    return result.stdout


def expression(rng, depth):
    if not depth:
        return rng.choice(["a", "b", "a", "b", str(rng.randint(-10000, 10000))])
    a = expression(rng, depth - 1)
    b = expression(rng, depth - 1)
    action = rng.choice(["+", "-", "*", "xor", "and", "or", "shl", "shr", "ushr", "/", "%", "neg", "inv", "if"])
    if action == "if":
        return f"(if ((a < b && b != 0) || a == 1) {a} else {b})"
    if action == "neg":
        return f"(-({a}))"
    if action == "inv":
        return f"({a}).inv()"
    if action in ("/", "%"):
        b = f"({b} or 1)"
    return f"({a} {action} {b})"


def generate(seed, count):
    rng = random.Random(seed)
    functions = [f"= {expression(rng, rng.randint(1, 4))}" for _ in range(count)]
    functions.extend([
        "= a / (b or 1)", "= a % (b or 1)", "= -a", "= a ushr b",
        "= (a shl b) or (b shr a)",
        "{ var total = a; for (i in 0 until (b and 31)) total += (i * b); return total }",
        "{ var a1 = a; var b1 = b; return (a1++ - b1--) * (a1 - b1) }",
        "{ var i = 0; var n = a; while (i < (b and 15)) { i++; if (i == 3) continue; n *= i; if (n < 0) break }; return n }",
        "= when (a) { 0 -> b; 1, 2 -> -b; else -> a + b }",
    ])
    names = [f"probe_{i}" for i in range(len(functions))]
    code = ['@file:Suppress("INTEGER_OVERFLOW", "UNUSED_PARAMETER")', "package sample",
            "@Target(AnnotationTarget.FUNCTION) annotation class CExport", ""]
    code.extend(f"@CExport fun {name}(a: Int, b: Int): Int {body}" for name, body in zip(names, functions))
    (DEST / "Cases.kt").write_text("\n".join(code) + "\n")
    invocations = "\n".join(f"        System.out.println(sample.CasesKt.{name}(a, b));" for name in names)
    (DEST / "Runner.java").write_text("""
public final class Runner {
    public static void main(String[] args) throws Exception {
        java.io.BufferedReader input = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
        for (String line; (line = input.readLine()) != null;) {
            String[] pair = line.split(" ");
            int a = Integer.parseInt(pair[0]), b = Integer.parseInt(pair[1]);
""" + invocations + "\n        }\n    }\n}\n")
    invocations = "\n".join(f'        printf("%" PRId32 "\\n", {name}(a, b));' for name in names)
    (DEST / "runner.c").write_text("""
#include <inttypes.h>
#include <stdio.h>
#include "cases.h"
int main(void) {
    int32_t a, b;
    while (scanf("%" SCNd32 " %" SCNd32, &a, &b) == 2) {
""" + invocations + "\n    }\n    return 0;\n}\n")
    edges = [0, 1, -1, 2, -2, 31, 32, 33, -33, -(1 << 31), (1 << 31) - 1]
    pairs = [(a, b) for a in edges for b in edges]
    pairs += [(rng.randint(-(1 << 31), (1 << 31)-1), rng.randint(-(1 << 31), (1 << 31)-1)) for _ in range(256)]
    data = "".join(f"{a} {b}\n" for a, b in pairs)
    (DEST / "inputs.txt").write_text(data)
    return functions, pairs, data


def parse_inputs(seed):
    rng = random.Random(seed)
    values = ["", " ", "\t\r", " +42 ", "\u00a0-17\u3000", "12", "0x1f", "-ff", "FFFF",
              "２３", "Ｆｆ", "١٢", "१२", "+", "-", "--1", "0", "-0", "a", "1_0", "2.0", "猫", "🚀"]
    for bits in (8, 16, 32, 64):
        edge = 1 << (bits - 1)
        values.extend(str(n) for n in (-edge - 1, -edge, -edge + 1, edge - 1, edge, edge + 1))
    for _ in range(192):
        digits = rng.choice(("01", "01234567", "0123456789", "0123456789ABCDef", "123X!\u00a0🌎"))
        values.append(rng.choice(("", "-", "+")) + "".join(rng.choice(digits) for _ in range(rng.randint(1, 32))))
    return values


def check_program(name, args, classes, jars, stdlib):
    source = ROOT / "tests/testData/inputs" / (name + ".kt")
    # Keep the oracle's type arguments and bodies identical. This marker only
    # admits an unconstrained parameter in the kZig frontend.
    markers = []
    if "@kzig.AllowAnyBound" in source.read_text():
        marker = DEST / "AllowAnyBound.kt"
        marker.write_text("package kzig\n@Target(AnnotationTarget.TYPE_PARAMETER) annotation class AllowAnyBound\n")
        markers.append(marker)
    run(JAVA / "java", "-cp", jars, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
        "-no-reflect", "-cp", stdlib, "-d", classes, *markers, source)
    expected = run(JAVA / "java", "-cp", str(classes) + os.pathsep + jars, name + "Kt", *args)
    (DEST / (name + "-jvm.txt")).write_text(expected)
    zig = DEST / (name + ".zig")
    run(KZIG, "compile", source, "--gc-stress", "-o", zig)
    for mode in ("Debug", "ReleaseFast"):
        executable = DEST / (name + "-" + mode)
        run(ZIG, "build-exe", zig, "-O", mode, f"-femit-bin={executable}")
        actual = run(executable, *args)
        (DEST / (name + "-" + mode + ".txt")).write_text(actual)
        if actual != expected:
            for line, (left, right) in enumerate(zip(expected.splitlines(), actual.splitlines()), 1):
                if left != right:
                    raise RuntimeError(f"{name} {mode} line {line}, JVM {left!r}, kZig {right!r}")
            raise RuntimeError(f"{name} {mode} output length mismatch")
        print(f"PASS {mode} {len(actual.splitlines())} {name} outputs")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--seed", type=lambda n: int(n, 0), default=0x4B5A49)
    parser.add_argument("--functions", type=int, default=48)
    opts = parser.parse_args()
    if not 1 <= opts.functions <= 256:
        parser.error("functions must be between 1 and 256")
    DEST.mkdir(parents=True, exist_ok=True)
    funcs, pairs, data = generate(opts.seed, opts.functions)
    jars = str(KZIG.parent.parent / "lib" / "*")
    classes = DEST / "classes"
    classes.mkdir(exist_ok=True)
    stdlib = next((KZIG.parent.parent / "lib").glob("kotlin-stdlib-*.jar"))
    start = time.monotonic()
    run(JAVA / "java", "-cp", jars, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
        "-no-reflect", "-cp", stdlib, "-d", classes, DEST / "Cases.kt")
    run(JAVA / "javac", "-proc:none", "-cp", str(classes) + os.pathsep + str(stdlib), "-d", classes,
        DEST / "Runner.java")
    oracle = run(JAVA / "java", "-cp", str(classes) + os.pathsep + jars, "Runner", data=data)
    (DEST / "jvm.txt").write_text(oracle)
    print(f"K2/JVM {len(funcs)} functions, {len(pairs)} inputs, {len(oracle.splitlines())} results")
    run(KZIG, "compile", DEST / "Cases.kt", "--emit-header", "-o", DEST / "cases.zig")
    for mode in ("Debug", "ReleaseFast"):
        obj = DEST / ("cases-" + mode + ".o")
        binary = DEST / ("run-" + mode)
        run(ZIG, "build-obj", DEST / "cases.zig", "-O", mode, f"-femit-bin={obj}")
        run(CC, DEST / "runner.c", obj, "-o", binary)
        actual = run(binary, data=data)
        (DEST / (mode + ".txt")).write_text(actual)
        if actual != oracle:
            for index, (left, right) in enumerate(zip(oracle.splitlines(), actual.splitlines())):
                if left != right:
                    row, function = divmod(index, len(funcs))
                    reason = f"probe_{function}{pairs[row]} {funcs[function]}\nJVM {left}, {mode} {right}"
                    (DEST / "failure.txt").write_text(reason + "\n")
                    raise RuntimeError(reason)
            raise RuntimeError("unexpected result length")
        print(f"PASS {mode} seed={opts.seed} sha256={hashlib.sha256(actual.encode()).hexdigest()[:12]}")
    check_program("Data", [], classes, jars, stdlib)
    check_program("Optional", [], classes, jars, stdlib)
    check_program("Enums", [], classes, jars, stdlib)
    check_program("Erased", [], classes, jars, stdlib)
    check_program("ErasedText", [], classes, jars, stdlib)
    check_program("Messages", [], classes, jars, stdlib)
    check_program("Inline", [], classes, jars, stdlib)
    check_program("TypeArguments", [], classes, jars, stdlib)
    check_program("GraphWalk", [], classes, jars, stdlib)
    check_program("Parse", parse_inputs(opts.seed), classes, jars, stdlib)
    print(f"Total time {time.monotonic() - start:.2f}s")


if __name__ == "__main__":
    main()
