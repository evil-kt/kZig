"""Keep the hosted adapter separate from the Core library it loads."""
import json
import tempfile
from run import ROOT, OUT, KZIG, ZIG, run, check

CASES=[
    (2, "20\nignored\n1\n", "count=2 skipped=1 sum=42"),
    (-1, "\u00a0 +９ \u3000\r\n١٠\n-5\n\u2002\n+\n", "count=3 skipped=1 sum=-14"),
    (1, "", "count=0 skipped=0 sum=0"),
    (3, "1\n-9223372036854775809\n\n13", "count=2 skipped=1 sum=42"),
]


def exercise(modes=("Debug","ReleaseFast")):
    folder=OUT/"hosted_sdk"
    folder.mkdir(parents=True,exist_ok=True)
    args=[KZIG,"compile",ROOT/"examples/lines","--emit-index","--stack-traces","--gc-stress",
          "--dump-sdk","--dump-capabilities","-o","lines.zig"]
    run(*args,"--sdk=core",reject="--sdk=core",cwd=folder)
    with tempfile.TemporaryDirectory(dir=folder) as cache:
        cold=run(*args,"--sdk=std","--cache",cache,cwd=folder)
        before=(folder/"lines.zig").read_bytes()
        hot=run(*args,"--sdk=std","--cache",cache,stderr=True,cwd=folder)
        check("cache hit:" in hot and before==(folder/"lines.zig").read_bytes(),"cache changed hosted code")
        check("kotlin.text.trim" in cold and "kotlin.text.toLongOrNull" in cold,"missing text implementation")
    (folder/"bindings.txt").write_text(cold)
    index=json.loads((folder/"lines.kzig.json").read_text())
    (folder/"Uncaught.kt").write_text((ROOT/"tests/sdk/Uncaught.kt").read_text())
    run(KZIG,"compile","Uncaught.kt","--sdk=std","--stack-traces","--gc-stress","-o","uncaught.zig",cwd=folder)
    for mode in modes:
        run(ZIG,"build-exe","lines.zig","-j2","-O",mode,"-femit-bin="+mode,cwd=folder)
        for scale,inp,out in CASES:
            actual=run(folder/mode,str(scale),stdin=inp,cwd=folder)
            check(actual.strip()==out,(mode,inp,out,actual))
        program=folder/("uncaught-"+mode)
        run(ZIG,"build-exe","uncaught.zig","-j2","-O",mode,"-femit-bin="+str(program),cwd=folder)
        message=run(program,"7",cwd=folder,stderr=True,reject="maximum -9 is less than minimum 12.")
        check("Uncaught.kt:" in message and "_Ranges.kt:" in message, "missing source or SDK trace")
        check("uncaught kZig exception 19 (AssertionError) — outer" in message and
              message.count("Caused by: ") == 2 and
              0 <= message.find("Caused by: 5 (IllegalStateException) — middle") <
              message.find("Caused by: 4 (IllegalArgumentException)"), message)
        (folder/(mode+"-exception.txt")).write_text(message)
        print("PASS",mode,"hosted input, Unicode and uncaught SDK exception")
    return dict(sources=len(index["sdkBindings"]),comparisons_per_mode=len(CASES)+1)
