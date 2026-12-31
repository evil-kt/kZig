"""Test the virtual root and failure path of the standalone compiler driver."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

from direct_build import KZIG, ROOT


def main():
    home = Path(os.getenv("KZIG_TOOLCHAIN_HOME", ROOT / ".kzig")).resolve()
    tools = home / "toolchains/kzig-0.17.1"
    binary = tools / ("kzig-driver.exe" if os.name == "nt" else "kzig-driver")
    report = json.loads((tools / "driver-source.json").read_text())
    if (not report["before"]["entries"] or report["before"] != report["after"] or
            hashlib.sha256(binary.read_bytes()).hexdigest() != report["binary_sha256"]):
        raise AssertionError("driver does not match verified upstream build")
    files = [ROOT / "tools/native/driver" / name for name in ("Driver.zig", "options.zig")]
    files += [ROOT / "compiler/backend/zig/src/main/zig" / name for name in ("AstBridge.zig", "CompilerInput.zig")]
    if {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in files} != report["driver_sha256"]:
        raise AssertionError("driver inputs changed; rerun prepare.py")
    print("PASS unchanged Zig compiler sources", report["before"]["entries"])
    # Exercise the normal lookup even if the parent shell selects a custom driver.
    env = dict(os.environ, KZIG_TOOLCHAIN_HOME=str(home))
    env.pop("KZIG_DRIVER", None)

    def invoke(*args, reject=False, environment=env):
        cmd = [KZIG, *args]
        result = subprocess.run(cmd, cwd=ROOT, env=environment, capture_output=True, text=True, timeout=180)
        if result.returncode != int(reject):
            raise RuntimeError(f"{cmd}\n{result.stderr[:1600]}")
        return result.stderr

    with tempfile.TemporaryDirectory(prefix="kZig driver ") as folder:
        path = Path(folder)
        tree = path / "probe.test.kza"
        obj = path / "probe.o"
        invoke("compile", ROOT / "tests/testData/inputs/Sample.kt", "--zig-backend=direct", "-o", tree)
        data = tree.read_bytes()
        invoke("build-obj", tree, "-O", "ReleaseFast", "-o", obj)
        if set(path.iterdir()) != {tree, obj}:
            raise AssertionError("unexpected source/intermediate output")
        def canonical():
            # Even identical builds can choose different builtin.zig cache ids
            # on this toolchain. Keep all other bytes, including application paths.
            return re.sub(rb"b/[a-f0-9]{32}/builtin\.zig", b"b/BUILTIN/builtin.zig", obj.read_bytes())

        original = canonical()
        invoke("build-obj", tree, "-O", "ReleaseFast", "-o", obj)
        if canonical() != original:
            raise AssertionError("non-reproducible control build")
        # The equally named on-disk file must never be used as the application.
        # A normal parse of this negative fixture would produce a syntax error.
        sentinel = tree.with_suffix(".zig")
        sentinel.write_bytes(b"invalid Zig input for a virtual-path collision\n")
        stamp = sentinel.stat().st_mtime_ns
        invoke("build-obj", tree, "-O", "ReleaseFast", "-o", obj)
        if (canonical() != original or sentinel.stat().st_mtime_ns != stamp or
                sentinel.read_bytes() != b"invalid Zig input for a virtual-path collision\n"):
            raise AssertionError("on-disk file affected virtual module")
        print("PASS same normalized object with absent and invalid same-name Zig file")
        expected = obj.read_bytes()
        missing = dict(env, KZIG_TOOLCHAIN_HOME=str(path / "empty installation"))
        log = invoke("build-obj", tree, "-o", obj, reject=True, environment=missing)
        if "kzig-driver missing" not in log or "prepare.py" not in log or obj.read_bytes() != expected:
            raise AssertionError(log[:600])
        print("PASS default driver lookup and missing-driver diagnostic without fallback")
        tree.write_bytes(data.replace(b"\nbinary ", b"\nunsupported ", 1))
        log = invoke("build-obj", tree, "-o", obj, reject=True)
        if "InvalidTag" not in log or obj.read_bytes() != expected:
            raise AssertionError(log[:600])
        invoke("compile", ROOT / "examples/uefi", "--zig-backend=direct", "--target=x86_64-uefi-none", "-o", tree)
        log = invoke("build-obj", tree, "--target=aarch64-freestanding", "-o", obj, reject=True)
        if (tree.name + ":" not in log or "kZig expects x86_64-uefi" not in log or
                sentinel.name + ":" in log or obj.read_bytes() != expected):
            raise AssertionError(log[:600])
        print("PASS invalid node and target rejected, diagnostics mapped to the real input")


if __name__ == "__main__":
    main()
