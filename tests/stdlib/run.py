#!/usr/bin/env python3
"""Reproduce the Kotlin stdlib audit without replacing kZig's installed frontend or backend."""
import argparse
import os
import platform
import shutil
import subprocess
import sys
from pathlib import Path

sys.dont_write_bytecode=True
from model import ROOT, WORK, SRC, VERSION, digest
from sources import prepare

TOOLS = Path(__file__).resolve().parent
LIB = ROOT/"tools/cli/build/install/kzig/lib"
JARS = sorted(LIB.glob("*.jar"))
CP = os.pathsep.join(map(str,JARS))
JAVA = Path(os.environ["JAVA_HOME"])/"bin"/"java" if os.getenv("JAVA_HOME") else shutil.which("java")
ENV = dict(os.environ,SDK_CP=CP,SDK_TOOLS=str(TOOLS),SDK_WORK=str(WORK),SDK_INPUT=str(SRC),
           PYTHONDONTWRITEBYTECODE="1",KZIG_AUDIT_BATCH="0",KZIG_STDLIB_FRIEND="0")
if JAVA:
    ENV.setdefault("JAVA_HOME",str(Path(JAVA).resolve().parents[1]))
if sys.platform=="darwin":
    ENV.setdefault("MACOSX_DEPLOYMENT_TARGET",".".join(platform.mac_ver()[0].split(".")[:2]))
ENV.setdefault("ZIG", "zig")
ENV.setdefault("ZIG_GLOBAL_CACHE_DIR", str(ROOT/".kzig/cache"))
ENV.setdefault("ZIG_LOCAL_CACHE_DIR", str(ROOT/".kzig/local"))

def execute(*args, env=None, log=None):
    kwargs=dict(cwd=ROOT,env=env or ENV,check=True)
    if log:
        with (WORK/log).open("w") as stream:
            subprocess.run(args,stdout=stream,stderr=subprocess.STDOUT,**kwargs)
    else:subprocess.run(args,**kwargs)

def kotlin(out, *names, extra=()):
    execute(JAVA,"-Xmx1200m","-cp",CP,"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib",
            "-no-reflect","-cp",CP,*extra,*names,"-d",WORK/out)

def run_tool(task,*args,env=None):
    execute(sys.executable,"-u",TOOLS/task,*args,env=env)

def run_probes():
    kotlin("probe",TOOLS/"Probe.kt")
    run_tool("probe_frontend.py")
    kotlin("adapter",WORK/"K2Frontend.kt",extra=["-Xfriend-paths="+str(next(LIB.glob("frontend-*.jar")))])
    for mode in ["raw","allowed","friend"]:
        cp=os.pathsep.join(([] if mode=="raw" else [str(WORK/"adapter")])+[str(WORK/"probe"),CP])
        execute(JAVA,"-Xmx1800m","-cp",cp,"ProbeKt",SRC,WORK/(mode+".jsonl"),"commonMain","commonNonJvmMain",
            env=dict(ENV,KZIG_AUDIT_BATCH="1" if mode=="raw" else "0",KZIG_STDLIB_FRIEND="1" if mode=="friend" else "0"))
    run_tool("force_zig.py","whole")

def metadata():
    kotlin("inventory", TOOLS/"Inventory.kt")
    execute(JAVA,"-Xmx1300m","-cp",str(WORK/"inventory")+os.pathsep+CP,"InventoryKt",SRC,WORK)
    options=["-Xmulti-platform","-Xmetadata-klib","-Xexpect-actual-classes","-Xallow-kotlin-package",
             "-Xstdlib-compilation","-Xreturn-value-checker=full","-Xcompanion-blocks",
             "-opt-in=kotlin.ExperimentalMultiplatform","-opt-in=kotlin.contracts.ExperimentalContracts",
             "-Xrender-internal-diagnostic-names","-Xdont-warn-on-error-suppression","-Xcollection-literals"]
    preceding=[]
    for stem,path in [("common","commonMain"),("commonNonJvmMain","commonNonJvmMain"),
                      ("src","repo/libraries/stdlib/native-wasm/src"),("wasi","repo/libraries/stdlib/native-wasm/wasi")]:
        target=WORK/("meta-"+stem)
        name="kotlin-stdlib-common" if not preceding else "kzig-"+stem
        args=[] if not preceding else ["-classpath",os.pathsep.join(preceding),"-Xrefines-paths="+",".join(preceding),
                                        "-Xfriend-paths="+",".join(preceding)]
        if stem in ("src","wasi"):args.append("-Xtarget-platform=Native")
        execute(JAVA,"-Xmx2200m","-cp",CP,"org.jetbrains.kotlin.cli.metadata.KotlinMetadataCompiler",
                *options,"-module-name",name,"-d",target,*args,SRC/path,log="meta-"+stem+".log")
        assert (target/"default/manifest").is_file()
        preceding.insert(0,str(target))
        print("PASS Kotlin metadata",path,flush=True)
    kotlin("graph",TOOLS/"DependencyGraph.kt")
    execute(JAVA,"-Xmx1800m","-XX:ActiveProcessorCount=5","-cp",str(WORK/"graph")+os.pathsep+CP,
        "DependencyGraphKt",SRC,WORK)

def main():
    steps=["metadata","files","slices","consumers","combined","report"]
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fetch",action="store_true",help="download missing upstream files only")
    parser.add_argument("--stage",choices=steps+["sources"],action="append",help="repeat in dependency order, default all")
    parser.add_argument("--resume-slices",action="store_true",help="only for unchanged toolchain, inputs and audited code")
    options=parser.parse_args()
    prepare(options.fetch)
    WORK.mkdir(parents=True,exist_ok=True)
    if options.stage==["sources"]:return
    if not JAVA or not list(LIB.glob(f"kotlin-compiler-embeddable-{VERSION}.jar")):
        sys.exit("Use JDK 21 and build :tools:cli:installDist first.")
    assert digest(LIB/f"kotlin-stdlib-{VERSION}.jar")=="6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7"
    for step in options.stage or steps:
        print("Stage",step,flush=True)
        if step=="metadata":metadata()
        if step=="files":run_probes()
        if step=="slices":
            run_tool("slices.py",env=dict(ENV,KZIG_RESUME="1" if options.resume_slices else "0"))
            run_tool("force_zig.py","slices")
        if step=="consumers":
            for name in ("consumers","helpers","relocated"):
                run_tool("consumers.py",env=dict(ENV,KZIG_REUSE_SUITE=name))
        if step=="combined":
            run_tool("source_first.py")
            run_tool("combined.py")
        if step=="report":
            run_tool("report.py")
            run_tool("explorer.py")
            run_tool("verify.py")

if __name__=="__main__":main()
