#!/usr/bin/env python3
"""Verify the exact CLI archive using a fresh home and paths containing spaces."""
import os
import hashlib
import json
import re
import subprocess
import tempfile
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
DIST = ROOT / "tools/cli/build/distributions/kzig-0.1.0-dev.zip"


def run(args, cwd, env, expected=0):
    process = subprocess.run(args, cwd=cwd, env=env, text=True, capture_output=True, timeout=120)
    if process.returncode != expected:
        raise RuntimeError(f"{args} exit {process.returncode}\n{process.stdout}\n{process.stderr}")
    return process


def verify_guide(script, home, env):
    """Each runnable Kotlin fence must stand alone, including its imports."""
    args = [script, "compile"]
    generated = []
    for page in ("guide", "tasks"):
        text = (ROOT / "docs" / (page + ".md")).read_text(encoding="utf-8")
        snippets = re.findall(r"^```kotlin\n(.*?)^```\s*$", text, re.MULTILINE | re.DOTALL)
        if not snippets:
            raise RuntimeError(f"no Kotlin examples in {page}.md")
        for index, snippet in enumerate(snippets, 1):
            source = home / f"{page}-{index}.kt"
            source.write_text(snippet, encoding="utf-8")
            target = source.with_suffix(".zig")
            if generated:
                args.append("--next")
            args.extend([source, "--emit-header", "-o", target])
            if page == "tasks":
                args.append("--experimental-tasks")
            generated.append(target)
    run(args, home, env)
    for path in generated:
        if not path.stat().st_size or not path.with_suffix(".h").is_file():
            raise RuntimeError(f"missing guide output for {path.name}")
    print(f"PASS {len(generated)} standalone guide and task snippets via the packaged CLI")


def verify_core(script, home, env):
    library = home / "Core SDK.klib"
    report = run([script, "stdlib", "--dump-sdk", "-o", library], home, env).stdout
    with ZipFile(next((script.parents[1] / "lib").glob("kzig-sdk-core-*.jar"))) as sdk:
        for notice in ("LICENSE.txt", "COPYRIGHT.txt", "NOTICE.txt", "origins.tsv", "contracts.tsv", "throwables.tsv"):
            if not sdk.read("META-INF/kzig/kotlin/" + notice):
                raise RuntimeError("missing Kotlin provenance: " + notice)
        bundle = sdk.read("kzig/sdk/core.klib")
    if library.read_bytes() != bundle or "kotlin.countOneBits" not in report:
        raise RuntimeError("bundled SDK does not rebuild from an empty home")
    source = home / "Core.kt"
    source.write_text((ROOT / "examples/core/Core.kt").read_text())
    output = home / "app.zig"
    opts = [script, "compile", source, "--sdk=core", "--core-klib", library,
            "--no-runtime", "--emit-index", "--cache", home / "Core cache", "-o", output]
    for state in ("verified:", "hit:"):
        process=run(opts, home, env)
        if "cache " + state not in process.stderr: raise RuntimeError(process.stderr)
        index=json.loads(output.with_suffix(".kzig.json").read_text())
        if index["coreFingerprint"] != hashlib.sha256(bundle).hexdigest() or not index["sdkBindings"]:
            raise RuntimeError("invalid SDK dependency in distribution")
    print("PASS SDK provenance, offline rebuild and hot application KLIB")


def verify():
    if not DIST.is_file():
        raise RuntimeError("build :tools:cli:distZip first")
    with tempfile.TemporaryDirectory(prefix="kzig dist ") as tmp:
        checkout = Path(tmp)
        home = checkout / "user"
        home.mkdir()
        with ZipFile(DIST) as archive:
            archive.extractall(checkout)
            unix = next(f for f in archive.infolist() if f.filename.endswith("/bin/kzig"))
            if not unix.external_attr >> 16 & 0o111:
                raise RuntimeError("Unix launcher lost its executable mode")
            script = checkout / unix.filename
            script.chmod(0o755)
        if os.name == "nt":
            script = script.with_suffix(".bat")
        env = dict(os.environ, HOME=str(home), GRADLE_USER_HOME=str(home / "fresh gradle"),
                   JAVA_OPTS=f'-Duser.home="{home}"')
        if os.name == "posix":
            env["PATH"] = "/usr/bin:/bin"
        run([script, "--help"], home, env)
        if "kZig 0.1.0-dev" not in run([script, "--version"], home, env).stdout:
            raise RuntimeError("missing distribution version")
        sample = home / "Sample.kt"
        sample.write_text((ROOT / "tests/testData/inputs/Sample.kt").read_text())
        output = home / "out folder"
        run([script, "compile", sample.name, "--emit-header", "--emit-index", "-o", output / "sample.zig"], home, env)
        if (output / "sample.zig").read_bytes() != (ROOT / "tests/testData/expected/sample.zig").read_bytes():
            raise RuntimeError("sample snapshot differs")
        if not all((output / name).is_file() for name in ["sample.kzig.json", "sample.h"]):
            raise RuntimeError("missing companion output")
        adapter = script.parents[1] / "share/kzig/ast"
        for unit in ("AstBridge.zig", "CompilerInput.zig"):
            if (adapter / unit).read_bytes() != (ROOT / "compiler/backend/zig/src/main/zig" / unit).read_bytes():
                raise RuntimeError("incorrect AST adapter in distribution")
        if (adapter / "prepare.py").read_bytes() != (ROOT / "tools/native/prepare.py").read_bytes():
            raise RuntimeError("incorrect driver build tool in distribution")
        for unit in ("Driver.zig", "options.zig"):
            if (adapter / "driver" / unit).read_bytes() != (ROOT / "tools/native/driver" / unit).read_bytes():
                raise RuntimeError("incorrect standalone driver in distribution")
        direct = home / "direct only"
        run([script, "compile", sample, "--zig-backend=direct", "-o", direct / "app.kza"], home, env)
        if [f.name for f in direct.iterdir()] != ["app.kza"] or not (direct / "app.kza").read_bytes().startswith(b"kzig-ast-v3 "):
            raise RuntimeError("direct compile published unexpected files")
        run([script, "compile", sample, "--zig-backend=ast", "-o", output / "tree.zig"], home, env)
        if (output / "tree.kzast").read_bytes().split(b"\n\n", 1)[1] != (output / "sample.zig").read_bytes():
            raise RuntimeError("packaged AST backend disagrees with sample")
        run([script, "compile", sample, "--target", "linux-aarch64-glibc", "--emit-index",
             "-o", output / "triple.zig", "--next", sample, "--targetOs=Linux", "--targetArch=aarch64",
             "--targetLib=glibc", "--emit-index", "-o", output / "axes.zig"], home, env)
        for suffix in (".zig", ".kzig.json"):
            if (output / ("triple" + suffix)).read_bytes() != (output / ("axes" + suffix)).read_bytes():
                raise RuntimeError(f"target forms produced different {suffix} outputs")
        if "kZig expects aarch64-linux-gnu" not in (output / "axes.zig").read_text():
            raise RuntimeError("target validation missing from generated source")
        print("PASS split target matches linux-aarch64-glibc")
        run([script, "compile", sample.name, "--no-runtime", "-o", output / "one.zig", "--next",
             ROOT / "examples/lines", "--gc-stress", "-o", output / "two.zig"], home, env)
        if (output / "one.zig").read_bytes() != (output / "sample.zig").read_bytes():
            raise RuntimeError("unexpected first batch output")
        if "kzt_readLine" not in (output / "two.zig").read_text():
            raise RuntimeError("missing second batch output")
        sample.write_text("fun identity(x: Int): Int = false")
        run([script, "compile", sample, "-o", output / "sample.zig"], home, env, 1)
        if (output / "sample.zig").read_bytes() != (ROOT / "tests/testData/expected/sample.zig").read_bytes():
            raise RuntimeError("a failed build changed existing output")
        args = [script, "compile", ROOT / "examples/modules/app", "--dep", "math=" + str(ROOT / "examples/modules/lib"),
                "--cache", home / "lib cache", "-o", output / "modules.zig"]
        for expected in ("verified:", "hit:"):
            proc = run(args, home, env)
            if "cache " + expected not in proc.stderr:
                raise RuntimeError(proc.stderr)
        print("PASS standalone archive, empty cache, CLI diagnostics, cold and hot KLIB")
        mixed = ROOT / "examples/zig-interop"
        run([script, "compile", mixed, "-o", output / "mixed.zig"], home, env)
        module, = output.glob("kzig_import_*.zig")
        if (module.read_bytes() != (mixed / "math.zig").read_bytes() or
                f'@import("{module.name}").add(' not in (output / "mixed.zig").read_text()):
            raise RuntimeError("missing Zig file import in packaged CLI output")
        print("PASS packaged Kotlin/Zig source compilation without a native toolchain")
        verify_guide(script, home, env)
        verify_core(script, home, env)


if __name__ == "__main__":
    verify()
