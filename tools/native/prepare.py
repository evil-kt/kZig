#!/usr/bin/env python3
"""Build kzig-driver from an unmodified, verified Zig source archive."""
import argparse
import ast
import hashlib
import json
import os
import signal
import sys
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import urllib.request

VERSION = "0.17.1"
ARCHIVE = f"zig-{VERSION}.tar.xz"
URL = f"https://ziglang.org/download/{VERSION}/{ARCHIVE}"
SHA256 = "1e89bf06610b769a8c77676c6c8d54b093a0db60f4891f2f91014829012f0e24"
SUFFIX = ".exe" if os.name == "nt" else ""
HERE = Path(__file__).resolve().parent
INPUTS = HERE if (HERE / "CompilerInput.zig").is_file() else HERE.parents[1] / "compiler/backend/zig/src/main/zig"


def checked_archive(path):
    if hashlib.sha256(path.read_bytes()).hexdigest() != SHA256:
        raise SystemExit(f"Unexpected checksum for {path}. Expected Zig {VERSION} sources from {URL}.")


def get_archive(path):
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=path.parent) as scratch:
            downloaded = Path(scratch) / ARCHIVE
            with urllib.request.urlopen(URL, timeout=120) as response, downloaded.open("wb") as out:
                shutil.copyfileobj(response, out)
            checked_archive(downloaded)
            downloaded.replace(path)
    checked_archive(path)


def build_compiler(command, src, env):
    # Avoid the full self-hosted code generator. Guard macOS against runaway
    # swap growth in the host toolchain, affecting only this build's process group.
    if sys.platform != "darwin":
        subprocess.run(command, cwd=src, env=env, check=True)
        return
    def swap_bytes():
        # statvfs reports the shared APFS container, df separates the VM volume.
        row = subprocess.check_output(["/bin/df", "-kP", "/System/Volumes/VM"], text=True).splitlines()[-1]
        return int(row.split()[2]) * 1024
    start = swap_bytes()
    with subprocess.Popen(command, cwd=src, env=env, start_new_session=True) as process:
        try:
            while process.poll() is None:
                try:
                    process.wait(timeout=1)
                except subprocess.TimeoutExpired:
                    if swap_bytes() - start > 4 * 1024**3:
                        raise SystemExit("Stopping compiler bootstrap after 4 GiB of additional swap use")
            if process.returncode:
                raise SystemExit(f"Zig compiler build failed ({process.returncode})")
        finally:
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGTERM)


def source_snapshot(src):
    """Include names and contents, even for untracked files created during a build."""
    digest = hashlib.sha256()
    count = 0
    for path in sorted(src.rglob("*")):
        if path.is_symlink():
            payload = b"L" + os.fsencode(path.readlink())
        elif path.is_file():
            payload = b"F" + hashlib.sha256(path.read_bytes()).digest()
        else:
            continue
        digest.update(path.relative_to(src).as_posix().encode() + b"\0" + payload + b"\0")
        count += 1
    return {"entries": count, "sha256": digest.hexdigest()}


def build_driver(zig, work, src, jobs, env):
    # The module root is the parent of the upstream tree. All generated
    # options, compiler inputs, caches and binaries stay outside that tree.
    driver = HERE / "driver"
    shutil.copyfile(driver / "Driver.zig", work / "Driver.zig")
    compiler = work / ("kzig-driver" + SUFFIX)
    before = source_snapshot(src)
    build_compiler([zig, "build-exe", f"-j{jobs}", "-fllvm", "-fstrip", "-O", "Debug",
                    "--stack", str(46 * 1024 * 1024), "--dep", "build_options", "--dep", "compiler_input",
                    "-Mroot=Driver.zig", f"-Mbuild_options={driver / 'options.zig'}",
                    f"-Mcompiler_input={INPUTS / 'CompilerInput.zig'}", f"-femit-bin={compiler}"], work, env)
    after = source_snapshot(src)
    if not before["entries"] or before != after:
        raise SystemExit("upstream tree changed during standalone driver build")
    print(f"Verified {before['entries']} upstream files: {before['sha256']}")
    return compiler, {"zig": VERSION, "archive_sha256": SHA256, "before": before, "after": after,
                      "driver_sha256": {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in (
                          driver / "Driver.zig", driver / "options.zig",
                          INPUTS / "AstBridge.zig", INPUTS / "CompilerInput.zig")}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zig", default=os.getenv("ZIG", "zig"))
    parser.add_argument("--archive", type=Path, help="verified Zig 0.17.1 source archive, for offline builds")
    parser.add_argument("--home", type=Path, default=Path(os.getenv("KZIG_TOOLCHAIN_HOME", ".kzig")))
    parser.add_argument("-j", type=int, default=1)
    args = parser.parse_args()
    zig = Path(shutil.which(args.zig) or args.zig).resolve()
    if not zig.is_file():
        raise SystemExit("Specify the Zig 0.17.1 host binary with --zig or ZIG")
    if subprocess.check_output([zig, "version"], text=True).strip() != VERSION:
        raise SystemExit(f"Expected the Zig {VERSION} host compiler")
    info = subprocess.check_output([zig, "env"], text=True)
    lib_dir = next(line.split(" = ", 1)[1].rstrip(",") for line in info.splitlines()
                   if line.strip().startswith(".lib_dir = "))
    library = Path(ast.literal_eval(lib_dir)).resolve()
    if not (library / "std/std.zig").is_file():
        raise SystemExit(f"Missing Zig standard library at {library}")
    home = args.home.resolve()
    archive = args.archive or home / "upstream/zig-compiler" / ARCHIVE
    if args.archive:
        checked_archive(archive)
    else:
        get_archive(archive)
    dest = home / "toolchains" / f"kzig-{VERSION}"
    dest.mkdir(parents=True, exist_ok=True)
    cache = home / "driver-cache"
    env = dict(os.environ, ZIG_LOCAL_CACHE_DIR=str(cache / "local"),
               ZIG_GLOBAL_CACHE_DIR=str(cache / "global"))
    output = dest / ("kzig-driver" + SUFFIX)
    with tempfile.TemporaryDirectory(dir=dest) as temp:
        work = Path(temp)
        with tarfile.open(archive) as tar:
            tar.extractall(work, filter="data")
        src = work / f"zig-{VERSION}"
        compiler, proof = build_driver(zig, work, src, args.j, env)
        subprocess.run([compiler, "version"], check=True)
        shutil.copyfile(src / "LICENSE", dest / "LICENSE")
        (dest / "zig.path").write_text(str(zig) + "\n", encoding="utf-8")
        (dest / "lib.path").write_text(str(library) + "\n", encoding="utf-8")
        proof["binary_sha256"] = hashlib.sha256(compiler.read_bytes()).hexdigest()
        (work / "driver-source.json").write_text(json.dumps(proof, indent=2) + "\n", encoding="utf-8")
        compiler.replace(output)
        (work / "driver-source.json").replace(dest / "driver-source.json")
    print("Installed", output)


if __name__ == "__main__":
    main()
