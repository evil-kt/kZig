"""Ordinary C caller of an SDK program with unsigned fields, no runtime."""
import json
from run import ROOT, OUT, CC, ZIG, KZIG, check, run


def cross_targets(src, folder, flags, fingerprint):
    targets = ("aarch64-linux-musl","x86_64-linux-gnu","aarch64-windows-msvc","x86_64-windows-gnu",
               "aarch64-uefi","x86_64-uefi","aarch64-freestanding","native")
    args=[KZIG,"compile"]
    for n, target in enumerate(targets):
        if n: args.append("--next")
        args.extend([src/"Boundary.kt","--target",target,"--sdk=core","--emit-header","--emit-index",
                     "--no-runtime",*flags,"-o",target+"/boundary.zig"])
    run(*args,cwd=folder)
    results={}
    for target in targets:
        directory=folder/target
        item=json.loads((directory/"boundary.kzig.json").read_text())
        check(item["coreFingerprint"]==fingerprint and not item["capabilities"],"unexpected ABI dependency")
        options=[] if target=="native" else ["-target",target]
        run(ZIG,"build-obj","boundary.zig",*options,"-j2","-O","ReleaseSmall","-femit-bin=boundary.o",cwd=directory)
        run(ZIG,"cc","-I.",*options,"-x","c++","-std=c++20","-ffreestanding","-nostdlib",
            "-c",src/"check.cpp","-o","check.o",cwd=directory)
        results[target]=(directory/"boundary.o").stat().st_size
        check(results[target]>0 and (directory/"check.o").stat().st_size>0, target)
    print("PASS unsigned C++20 layouts",len(results),"targets")
    return results


def exercise(klib=None, modes=("Debug", "ReleaseFast")):
    folder = OUT/"abi"
    folder.mkdir(parents=True,exist_ok=True)
    src = ROOT/"tests/sdk/abi"
    flags=["--core-klib",klib] if klib else []
    report=run(KZIG,"compile",src/"Boundary.kt","--sdk=core","--emit-index","--dump-sdk","--dump-capabilities",
               "--no-runtime","--no-gc","--no-exceptions","--single-threaded","--emit-header",
               "-o","boundary.zig",*flags,cwd=folder)
    (folder/"bindings.txt").write_text(report)
    index=json.loads((folder/"boundary.kzig.json").read_text())
    check("runtime=none" in report and "kotlin.uintCompare" in report and "kotlin.uintToULong" in report,
          "required unsigned ABI contracts did not bind")
    for mode in modes:
        run(ZIG,"build-obj","boundary.zig","-O",mode,"-j2","-femit-bin=boundary.o",cwd=folder)
        run(CC,"-Wall","-Wextra","-Werror","-std=c11","-I.",src/"caller.c","boundary.o","-o",mode,cwd=folder)
        check(run(folder/mode,cwd=folder).strip()=="PASS 4096","C ABI failure")
        print("PASS",mode,"4096 C ABI inputs")
    return dict(sources=len(index["sdkBindings"]), comparisons_per_mode=4096,
                objects=cross_targets(src,folder,flags,index["coreFingerprint"]))
