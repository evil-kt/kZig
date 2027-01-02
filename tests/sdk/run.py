#!/usr/bin/env python3
"""Exercise the installed SDK, including all audited call sites, without an upstream checkout."""
import csv
import hashlib
import json
import os
from pathlib import Path
import platform
import shlex
import subprocess
import sys
import zipfile

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/core-sdk"
KZIG = Path(os.environ.get("KZIG", ROOT / "tools/cli/build/install/kzig/bin/kzig")).resolve()
ZIG = os.environ.get("ZIG", "zig")
CC = os.environ.get("CC", "cc")
JAVA = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if os.environ.get("JAVA_HOME") else "java"
INPUTS = [-7, -3, -1, 0, 1, 2, 3, 4, 5, 7, 13, 20, 31, 42, 63, 95]

def check(ok, message):
    if not ok:
        raise RuntimeError(message)

def run(*cmd, reject=None, cwd=OUT, stdin=None, stderr=False):
    with (OUT / "commands.log").open("a") as log:
        log.write(shlex.join(map(str,cmd))+"\n")
    result = subprocess.run(cmd, cwd=cwd, input=stdin, capture_output=True, text=True, timeout=270)
    if reject is not None:
        check(result.returncode != 0 and reject in result.stderr, (result.returncode, result.stderr[:900]))
    else:
        check(result.returncode == 0, (cmd, result.returncode, result.stderr[:1800]))
    return result.stderr if stderr else result.stdout

def compile_jvm(source, entry, stdin=None, *, assertions=False):
    libs = KZIG.parents[1] / "lib"
    jars = str(libs/"*")
    stdlib = next(libs.glob("kotlin-stdlib-*.jar"))
    classes = OUT / "classes" / entry
    run(JAVA,"-Xmx1g","-cp",jars,"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-reflect","-no-stdlib",
        "-cp",stdlib,"-d",classes,source)
    return run(JAVA,*(["-ea"] if assertions else []),"-cp",str(classes)+os.pathsep+jars,entry,stdin=stdin)

def verify_distribution():
    klib = OUT / "rebuilt.klib"
    result=run(KZIG,"stdlib","-o",klib,"--dump-sdk")
    summary,catalog_text=result.split("\n",1)
    print(summary)
    with zipfile.ZipFile(next((KZIG.parents[1]/"lib").glob("kzig-sdk-core-*.jar"))) as jar:
        bundle = jar.read("kzig/sdk/core.klib")
    check(klib.read_bytes()==bundle, "offline recompilation of the bundled SDK changed the KLIB")
    rebuilt=OUT/"from-sources.klib"
    run(KZIG,"stdlib",ROOT/"sdk/core/src","-o",rebuilt)
    check(rebuilt.read_bytes()==bundle, "project SDK differs from shipped SDK")
    with zipfile.ZipFile(klib) as archive:
        check(archive.testzip() is None, "damaged SDK")
        catalog=archive.read("default/resources/kzig/manifest").decode().splitlines()
        check(catalog_text==archive.read("default/resources/kzig/catalog.tsv").decode(),"CLI SDK inventory differs")
        for notice in ("LICENSE.txt","COPYRIGHT.txt","NOTICE.txt"):
            check(archive.read("default/resources/kzig/kotlin/"+notice)==(ROOT/"sdk/core/upstream"/notice).read_bytes(),
                  "missing or stale notice "+notice)
        for src in (ROOT/"sdk/core/src").rglob("*.kt"):
            entry="default/resources/kzig/src/"+src.relative_to(ROOT/"sdk/core/src").as_posix()
            check(archive.read(entry).decode()==src.read_text(),src)
    details = dict(field.split("=",1) for field in summary.split())
    check(details["sha256"]==hashlib.sha256(bundle).hexdigest(), "reported SDK fingerprint differs")
    check(int(details["functions"])==int(catalog[2]), "manifest and reported SDK size differ")
    return {k:(int(v) if k in ("functions","files","classes","primitives") else v) for k,v in details.items()}

def records():
    with (ROOT/"docs/stdlib-2.5.0/verified.csv").open(encoding="utf-8-sig",newline="") as data:
        rows = {entry["ID"]:entry for entry in csv.DictReader(data)}
    check(len(rows)==267,"unexpected audit sample count")
    return rows

def oracle(rows):
    body=['@file:Suppress("DEPRECATION","DEPRECATION_ERROR")','import kotlin.experimental.*']
    body.extend(f'fun evaluate_{k}(n:Int):Int {{ {r["调用"]} }}' for k,r in rows.items())
    body.append('fun main() { val ns=intArrayOf('+','.join(map(str,INPUTS))+')')
    body.extend('for(i in ns) println("'+k+' "+evaluate_'+k+'(i))' for k in rows)
    body.append("}")
    src=OUT/"Oracle.kt"
    src.write_text("\n".join(body)+"\n")
    expected=compile_jvm(src,"OracleKt")
    (OUT/"jvm.txt").write_text(expected)
    return expected

def check_origins(index, rows):
    with (ROOT/"sdk/core/upstream/origins.tsv").open(encoding="utf-8",newline="") as stream:
        origins={(t["sdk_path"], int(t["line"])):t for t in csv.DictReader(stream,delimiter="\t")}
    hits=set()
    for entry in index["sdkBindings"]:
        src=entry["location"]
        origin=origins.get((src["path"],src["start"]["line"]))
        if origin:
            hits.add((origin["upstream_path"],origin["upstream_line"]))
    for row in rows.values():
        file,line=row["链接"].split("/libraries/stdlib/",1)[1].rsplit("#L",1)
        check(("libraries/stdlib/"+file,line) in hits, "missing source binding "+row["签名"])
    return len(hits)

def callers(rows, arena, expected, library):
    # The implementation can now carry the six scalar range diagnostics as values.
    subset=rows
    folder=OUT/(arena or "managed")
    folder.mkdir(exist_ok=True)
    body=['import kzig.*','import kotlin.experimental.*']
    c=['#include "audit.h"','#include <stdio.h>',
       'static int32_t ns[] = {'+', '.join(map(str, INPUTS))+'};',
       'static void check_one(const char *name, int32_t (*fn)(int32_t)) {',
       '    for (unsigned i=0; i<sizeof ns/sizeof ns[0]; ++i) {',
       '        int32_t result=fn(ns[i]);',
       '        if (kzig_last_error()) { fprintf(stderr,"%s: error %d\\n",name,(int)kzig_last_error()); return; }',
       '        printf("%s %d\\n",name,(int)result);','    }','}','int main(void) {']
    for k,r in subset.items():
        if arena:
            body.append(f'private fun invoke_{k}(n:Int):Int {{ {r["调用"]} }}')
            strict = "true" if arena == "strict" else "false"
            body.append(f'@CExport fun sdk_{k}(n:Int):Int = arena(strict = {strict}) {{ invoke_{k}(n) }}')
        else:
            body.append(f'@CExport fun sdk_{k}(n:Int):Int {{ {r["调用"]} }}')
        c.append(f'    check_one("{k}", sdk_{k});')
    c+=['    return 0;', '}']
    (folder/"Cases.kt").write_text("\n".join(body)+"\n")
    (folder/"caller.c").write_text("\n".join(c)+"\n")
    flags=["--no-gc","--single-threaded"] if arena else ["--gc-stress","--core-klib",OUT/"rebuilt.klib"]
    dump=run(KZIG,"compile","Cases.kt","--sdk=core","--dump-sdk","--emit-index","--emit-header",
             "--dump-capabilities","-o","audit.zig",*flags,cwd=folder)
    (folder/"sdk.txt").write_text(dump)
    info=json.loads((folder/"audit.kzig.json").read_text())
    check(info["coreFingerprint"]==library["sha256"],"wrong SDK selected")
    check(("local-gc" in info["capabilities"]) != arena,"incorrect storage services")
    hits=check_origins(info,subset)
    oracle_rows=[line for line in expected.splitlines() if line.split()[0] in subset]
    check(len(oracle_rows)==len(subset)*len(INPUTS),"oracle size")
    for mode in ("Debug","ReleaseFast"):
        obj=folder/(mode+".o")
        exe=folder/mode
        run(ZIG,"build-obj","audit.zig","-O",mode,"-j2",f"-femit-bin={obj}",cwd=folder)
        run(CC,"-Wall","-Wextra","-Werror","-std=c11","caller.c",obj,"-o",exe,cwd=folder)
        got=run(exe,cwd=folder)
        (folder/(mode+".txt")).write_text(got)
        values=got.splitlines()
        if values!=oracle_rows:
            mismatch=next(((a,b) for a,b in zip(values,oracle_rows) if a!=b),None)
            raise RuntimeError((mode,len(values),len(oracle_rows),mismatch))
        print(f"PASS {folder.name} {mode}, {len(subset)} calls, {hits} source bindings, {len(values)} JVM comparisons")
    return dict(cases=len(subset),sources=hits,comparisons_per_mode=len(oracle_rows))

def main():
    os.environ.setdefault("JAVA_OPTS","-Xmx1g")
    if sys.platform=="darwin":
        os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET",".".join(platform.mac_ver()[0].split(".")[:2]))
    OUT.mkdir(exist_ok=True,parents=True)
    (OUT/"commands.log").write_text("")
    for script in ("generate_math.py", "generate_arrays.py", "status.py"):
        run(sys.executable, ROOT/"sdk/tools"/script, "--check")
    library=verify_distribution()
    samples=records()
    expected=oracle(samples)
    output=dict(library=library,modes=["Debug","ReleaseFast"],managed=callers(samples,False,expected,library),
                arena=callers(samples,"arena",expected,library), strict=callers(samples,"strict",expected,library))
    from numeric import exercise as numeric
    from unsigned import exercise as unsigned
    from arrays import exercise as arrays
    from extrema import exercise as extrema
    from edges import exercise as edges
    from characters import exercise as characters
    from text import exercise as strings
    from collections_sdk import exercise as collections
    from factories import exercise as factories
    from abi_check import exercise as abi
    from overloads import exercise as overloads
    from diagnostics import exercise as diagnostics
    from exceptions import exercise as exceptions
    from search import exercise as search
    from limits import exercise as limits
    from hosted_sdk import exercise as hosted_sdk
    from coverage_sdk import summarize
    from custom import exercise as custom
    for name, suite in (("numbers",numeric), ("unsigned",unsigned), ("arrays",arrays), ("edges",edges), ("extrema",extrema),
                        ("characters",characters), ("text",strings), ("collections",collections), ("factories",factories),
                        ("overloads",overloads), ("abi",abi), ("diagnostics",diagnostics), ("exceptions",exceptions),
                        ("search",search), ("limits",limits), ("hosted_sdk",hosted_sdk)):
        output[name]=suite()
    output["coverage"]=summarize(output)
    output["custom"]=custom()
    (OUT/"results.json").write_text(json.dumps(output,indent=2)+"\n")

if __name__=="__main__": main()
