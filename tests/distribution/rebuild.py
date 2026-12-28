#!/usr/bin/env python3
"""Rebuild only the local source archive and compare complete ZIP files."""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import subprocess
import tempfile
from xml.etree import ElementTree
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "build"
REPORT = BUILD / "reports/kzig"


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def digest(file):
    hasher = hashlib.sha256()
    with file.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def intended_sources():
    files = {PurePosixPath(p) for p in ("README.md", "TODO.md", ".gitignore", "gradle.properties",
                                        "gradlew", "gradlew.bat")}
    files.update(PurePosixPath(p.name) for p in ROOT.glob("*.gradle.kts"))
    for folder in ("compiler", "gradle", "sdk", "tools", "runtime", "examples", "tests", "docs"):
        for path, dirs, names in os.walk(ROOT / folder):
            dirs[:] = [d for d in dirs if d not in (".git", ".idea", ".gradle", ".kzig", ".kotlin",
                                                   "__pycache__", "build")]
            for name in names:
                if name not in (".DS_Store", "local.properties") and not name.endswith(".iml"):
                    files.add(PurePosixPath((Path(path) / name).relative_to(ROOT).as_posix()))
    return files


def unpack(archive, directory):
    # Never run a downloaded or externally supplied build script. Every file
    # must be in this workspace and exactly match its source archive member.
    count = 0
    seen = set()
    with ZipFile(archive) as bundle:
        for entry in bundle.infolist():
            logical = PurePosixPath(entry.filename)
            require(logical.parts and logical.parts[0] == "kZig" and not logical.is_absolute()
                    and ".." not in logical.parts and "\\" not in entry.filename, entry.filename)
            require(not {".git", ".gradle", ".kzig", ".kotlin", "build", "__pycache__"}.intersection(logical.parts),
                    "unexpected archive entry " + entry.filename)
            if entry.is_dir():
                continue
            relative = logical.relative_to("kZig")
            require(relative not in seen, "duplicate entry " + entry.filename)
            seen.add(relative)
            current = ROOT / relative
            require(current.resolve().is_relative_to(ROOT) and current.is_file()
                    and current.read_bytes() == bundle.read(entry), "source mismatch " + entry.filename)
            if relative == PurePosixPath("gradlew"):
                require(entry.external_attr >> 16 & 0o111, "missing execute permission on Gradle wrapper")
            bundle.extract(entry, directory)
            count += 1
    expected = intended_sources()
    require(seen == expected, f"archive inventory mismatch: {sorted(seen ^ expected)}")
    root = directory / "kZig"
    if os.name != "nt":
        (root / "gradlew").chmod(0o755)
    return root, count


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--version", required=True)
    parser.add_argument("--idea-home", type=Path)
    options = parser.parse_args()
    version = options.version
    require(version and all(c.isalnum() or c in "-.+" for c in version), "unexpected version")
    sources = Path("build/distributions", f"kzig-{version}-source.zip")
    files = [sources, Path("tools/cli/build/distributions", f"kzig-{version}.zip")]
    wrapper = "gradlew.bat" if os.name == "nt" else "./gradlew"
    args = [wrapper, "check", "checkDocs", ":tools:cli:distZip", "sourceZip", "--max-workers=2", "--offline",
            "--console=plain", "--no-build-cache", "--warning-mode", "fail"]
    if options.idea_home:
        args += [f"-Pkzig.ideaHome={options.idea_home.resolve()}", ":tools:intellij-plugin:build"]
        files.append(Path("tools/intellij-plugin/build/distributions", f"kzig-inlays-{version}.zip"))
    REPORT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="source rebuild ", dir=BUILD) as temp:
        project, count = unpack(ROOT / sources, Path(temp))
        print("PASS verified", count, "source files")
        log = REPORT / "rebuild.log"
        with log.open("w") as stream:
            process = subprocess.run(args, cwd=project, stdout=stream, stderr=subprocess.STDOUT, timeout=900)
        # Preserve assertion context before the independent checkout is removed.
        reports = [path for group in ("compiler", "tools")
                   for path in (project / group).glob("**/build/test-results/test/TEST-*.xml")]
        suites = [ElementTree.parse(path).getroot() for path in reports]
        if process.returncode:
            with log.open("a") as stream:
                for suite in suites:
                    for case in suite.iter("testcase"):
                        for failure in [*case.findall("failure"), *case.findall("error")]:
                            print(case.get("classname"), case.get("name"), failure.get("message"), file=stream)
            raise RuntimeError("rebuild failed\n" + log.read_text(errors="replace")[-3000:])
        tests = sum(int(s.attrib["tests"]) - int(s.attrib["skipped"]) for s in suites)
        require(tests and not any(int(s.attrib[k]) for s in suites for k in ("failures", "errors")), "missing tests")
        entries = {}
        for path in files:
            source_hash = digest(ROOT / path)
            rebuilt_hash = digest(project / path)
            require(source_hash == rebuilt_hash, f"archive mismatch {path}: {source_hash} {rebuilt_hash}")
            entries[path.name] = source_hash
            print("PASS identical", path.name, source_hash)
        output = dict(source_files=count, tests=tests, build_cache=False, offline=True, sha256=entries)
        (REPORT / "rebuild.json").write_text(json.dumps(output, indent=2) + "\n", encoding="utf-8")
        print("PASS independent rebuild,", tests, "tests")


if __name__ == "__main__":
    main()
