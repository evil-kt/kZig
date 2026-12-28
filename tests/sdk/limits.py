"""Native-only checks. Never allocate a large string in the JVM oracle."""
import json
from run import OUT, CC, ZIG, KZIG, check, run


def exercise(klib=None,modes=("Debug","ReleaseFast")):
    folder=OUT/"limits"
    folder.mkdir(parents=True,exist_ok=True)
    (folder/"Limits.kt").write_text("""
import kzig.*
@CExport
fun sizeCheck(n: Int): Int {
    return try {
        arena(strict = true, capacity = 1024) { "ab".repeat(n).length }
    } catch (e: OutOfMemoryError) { -1 }
      catch (e: IllegalArgumentException) { -2 }
}
@CExport
fun bounded(n: Int): Int = arena(strict = true, capacity = 8192) {
    val a=intArrayOf(n,1,2,3)
    val b=a.copyOf()
    b.copyInto(b,1,0,3)
    b.filter { it>0 }.map { it+1 }.sum()
}
""")
    (folder/"caller.c").write_text("""
#include "limits.h"
#include <stdio.h>
int main(void) {
    if(sizeCheck(INT32_MAX)!=-1 || sizeCheck(-1)!=-2 || sizeCheck(0)!=0 ||
       sizeCheck(1)!=2 || sizeCheck(4)!=8 || bounded(5)!=17 || bounded(-7)!=5) return 1;
    if (kzig_last_error()) return 2;
    puts("PASS 7");
}
""")
    flags=["--core-klib",klib] if klib else []
    log=run(KZIG,"compile","Limits.kt","--sdk=core","--emit-header","--emit-index","--no-gc",
            "--single-threaded","--dump-capabilities","--dump-sdk","-o","limits.zig",*flags,cwd=folder)
    (folder/"bindings.txt").write_text(log)
    index=json.loads((folder/"limits.kzig.json").read_text())
    check("class kotlin.OutOfMemoryError" in log and "local-gc" not in index["capabilities"],
          "missing exception contract or unwanted GC")
    for mode in modes:
        run(ZIG,"build-obj","limits.zig","-O",mode,"-j2","-femit-bin=limits.o",cwd=folder)
        run(CC,"-Wall","-Werror","-std=c11","caller.c","limits.o","-o",mode,cwd=folder)
        check(run(folder/mode,cwd=folder).strip()=="PASS 7","fixed-capacity operation failed")
        print("PASS",mode,"7 fixed-capacity checks")
    return dict(sources=len(index["sdkBindings"]),comparisons_per_mode=7)
