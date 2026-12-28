"""New public SDK declarations, cache parity and visibility in a separately compiled app."""
import json
import tempfile
import zipfile
from run import OUT, ROOT, CC, KZIG, ZIG, check, run


def exercise():
    src = ROOT/"examples/custom-sdk"
    folder = OUT/"custom"
    folder.mkdir(exist_ok=True)
    klib = folder/"user library.klib"
    report = run(KZIG,"stdlib",src/"sdk","-o",klib,"--dump-sdk",cwd=folder)
    check("internal\tkzig-helper\tkotlin.samples.hiddenDouble" in report,"missing private dependency")
    output = folder/"Custom.zig"
    with tempfile.TemporaryDirectory(dir=folder) as cache:
        args = [KZIG, "compile", src/"App.kt", "--sdk=core", "--gc-stress",
                "--cache",cache, "--core-klib",klib, "--emit-header","--emit-index","-o",output]
        previous = None
        for state in ["verified:", "hit:"]:
            trace = run(*args, cwd=folder, stderr=True)
            check("cache "+state in trace, trace)
            artifacts = [(folder/("Custom."+ext)).read_bytes() for ext in ("zig","h","kzig.json")]
            check(previous is None or previous==artifacts, "cache changed custom Core output")
            check(b"SDK signature" not in artifacts[0],"type-only bootstrap stub reached Zig")
            previous = artifacts
    bindings = json.loads(artifacts[-1])["sdkBindings"]
    check(len(bindings)==7,"unexpected custom SDK bindings")
    for mode in ("Debug","ReleaseFast"):
        run(ZIG,"build-obj","Custom.zig","-O",mode,"-j2","-femit-bin=Custom.o",cwd=folder)
        run(CC,"-std=c11","-Wall","-Wextra","-Werror","-I.",src/"caller.c","Custom.o","-o",mode,cwd=folder)
        check(run(folder/mode,cwd=folder).strip()=="32 14","extra SDK API returned wrong values")
    app = folder/"Private.kt"
    app.write_text("fun invalid() = kotlin.samples.hiddenDouble(42)\n")
    run(KZIG,"compile",app,"--sdk=core","--core-klib",klib,"-o",output,reject="hiddenDouble",cwd=folder)
    app.write_text("package kotlin.samples\nfun masquerade() = 7\n")
    run(KZIG,"compile",app,"--sdk=core","--core-klib",klib,"-o",output,reject="kotlin",cwd=folder)
    # A ZIP can be structurally intact even when its companion sources and IR differ.
    bad = folder/"changed.klib"
    with zipfile.ZipFile(klib) as bundle, zipfile.ZipFile(bad,"w") as copy:
        for item in bundle.namelist():
            data = bundle.read(item)
            if item.endswith("/Api.kt"): data += b"// changed\n"
            copy.writestr(item,data)
    run(KZIG,"compile",src/"App.kt","--sdk=core","--core-klib",bad,"-o",output,reject="manifest",cwd=folder)
    check(output.read_bytes()==previous[0],"a rejected compilation replaced a valid artifact")
    print("PASS added SDK API, cold/hot KLIB, native calls, access control and artifact checks")
    return dict(bindings=len(bindings),cache=["verified","hit"],rejected=3)
