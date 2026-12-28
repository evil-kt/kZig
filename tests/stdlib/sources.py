"""Materialize a pinned upstream snapshot. Network is opt-in; never update an existing checkout."""
from model import SRC, COMMIT, VERSION, digest, verify_sources
from pathlib import Path, PurePosixPath
from zipfile import ZipFile
import argparse, json, subprocess, tempfile

COORDINATES=f"https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/{VERSION}/"
MODULE=f"kotlin-stdlib-{VERSION}.module"
MODULE_SHA256="cd3c4dba3b806257e8fb6b7fe0e1ad4ec936bb81efe2ea9ae960810a070cb5f8"
SPARSE=["libraries/stdlib","kotlin-native/runtime/src/main/kotlin","kotlin-native/Interop/Runtime/src/main/kotlin",
        "kotlin-native/Interop/Runtime/src/native/kotlin","license"]

def prepare(online=False):
    SRC.mkdir(exist_ok=True,parents=True)
    def get(name,expected):
        assert Path(name).name==name
        target=SRC/name
        if not target.exists() and online:
            with tempfile.TemporaryDirectory(dir=SRC) as tmp:
                part=Path(tmp)/name
                subprocess.run(["curl","--proto","=https","-fsSL","--max-time","120",
                                "-o",part,COORDINATES+name],check=True)
                assert digest(part)==expected, name
                part.rename(target)
        if not target.is_file():raise FileNotFoundError(f"{target} missing. Re-run sources.py with --fetch")
        assert digest(target)==expected, name
        return target
    module=get(MODULE,MODULE_SHA256)
    info=json.loads(module.read_text())
    assert info["component"]["version"]==VERSION
    metadata={f["name"]:f for v in info["variants"] for f in v.get("files",[])}
    records={MODULE:MODULE_SHA256}
    for suffix in ("common-sources","sources","all"):
        name=f"kotlin-stdlib-{VERSION}-{suffix}.jar"
        checksum=metadata[name]["sha256"]
        artifact=get(name,checksum)
        records[name]=checksum
        with ZipFile(artifact) as zipfile:
            for file in zipfile.namelist():
                if file=="META-INF/kotlin-project-structure-metadata.json":
                    dest=SRC/"kotlin-project-structure-metadata.json"
                elif file.endswith(".kt"):
                    path=PurePosixPath(file)
                    assert not path.is_absolute() and ".." not in path.parts and "\\" not in file
                    dest=SRC/path
                else:
                    continue
                content=zipfile.read(file)
                if not dest.exists():
                    dest.parent.mkdir(exist_ok=True,parents=True)
                    dest.write_bytes(content)
                assert dest.read_bytes()==content, f"modified snapshot or inconsistent common source: {dest}"
    repo=SRC/"repo"
    if not repo.exists() and online:
        subprocess.run(["git","clone","--quiet","--depth","1","--single-branch","--branch","v"+VERSION,
            "--filter=blob:none","--sparse","https://github.com/JetBrains/kotlin.git",repo],check=True)
        subprocess.run(["git","-C",repo,"sparse-checkout","set",*SPARSE],check=True)
    if not repo.is_dir():raise FileNotFoundError(f"{repo} missing. Use --fetch for first run")
    assert subprocess.check_output(["git","-C",repo,"rev-parse","HEAD"],text=True).strip()==COMMIT
    assert not subprocess.check_output(["git","-C",repo,"status","--porcelain","--",*SPARSE],text=True).strip()
    paths=verify_sources()
    print("Verified",len(paths),"published common / non-JVM / web files at",COMMIT)
    return records

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--fetch", action="store_true")
    print(prepare(parser.parse_args().fetch))
