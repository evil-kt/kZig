"""Check all UTF-16 code units against the upstream portable tables on JVM."""
import json
import re
from run import ROOT, OUT, KZIG, CC, ZIG, check, run, compile_jvm

SRC = ROOT/"sdk/core/src"
FOLDER = OUT/"characters"
PROBE = """
fun charProbe(n: Int): Long {
    val c = n.toChar()
    var flags = 0
    if (c.isDigit()) flags+=1
    if (c.isLetter()) flags+=2
    if (c.isLetterOrDigit()) flags+=4
    if (c.isUpperCase()) flags+=8
    if (c.isLowerCase()) flags+=16
    if (c.isWhitespace()) flags+=32
    if (c.isISOControl()) flags+=64
    if (c.isHighSurrogate()) flags+=128
    if (c.isLowSurrogate()) flags+=256
    if (c.isSurrogate()) flags+=512
    val digit = (c.digitToIntOrNull() ?: -1)+1
    return (flags.toLong() shl 40) or (digit.toLong() shl 32) or (c.uppercaseChar().code.toLong() shl 16) or c.lowercaseChar().code.toLong()
}
"""

def portable_oracle():
    # Compile the very same Kotlin tables with a second backend. Android/JDK
    # versions of Character may use a different Unicode database. Compare
    # against those as well, but do not "fix" the upstream Native tables.
    ref = FOLDER/"reference"
    ref.mkdir(exist_ok=True)
    shared = SRC/"actual/shared"
    sources = list(shared.glob("_*Chars.kt")) + list(shared.glob("_*Mappings.kt"))
    sources += [shared/"Char.kt",shared/"nonJvm/Char.kt",SRC/"actual/native/CharNative.kt",
                SRC/"common/commonNonJvmMain/kotlin/text/UnicodeProperties.kt"]
    for f in sources:
        text = f.read_text().replace("package kotlin.text","package reference")
        text = re.sub(r"^internal expect fun .*$", "", text, flags=re.M)
        text = text.replace("actual fun ", "fun ")
        (ref/(f.parent.name + f.name)).write_text(text)
    (ref/"Host.kt").write_text("package host\n"+PROBE)
    native = PROBE.replace("c.digitToIntOrNull() ?: -1", "digitOf(c, 10)")
    (ref/"Oracle.kt").write_text("package reference\n"+native+"""
fun main() {
    for(n in 0..65535) println(charProbe(n).toString() + " " + host.charProbe(n))
}
""")
    output = compile_jvm(ref, "reference.OracleKt")
    pairs = [line.split() for line in output.splitlines()]
    check(len(pairs)==65536 and all(len(row)==2 for row in pairs), "Unicode oracle size")
    differences = [(f"U+{i:04X}",a,b) for i,(a,b) in enumerate(pairs) if a!=b]
    (FOLDER/"jdk-differences.json").write_text(json.dumps(differences,indent=1)+"\n")
    return [a for a,b in pairs], len(differences)


def exercise(klib=None, modes=("Debug","ReleaseFast")):
    FOLDER.mkdir(exist_ok=True, parents=True)
    (FOLDER/"Chars.kt").write_text("import kzig.*\n@CExport "+PROBE.lstrip())
    (FOLDER/"caller.c").write_text("""
#include "chars.h"
#include <stdio.h>
int main(void) {
    for (int n=0;n<65536;n++) {
        long long v=(long long)charProbe(n);
        if (kzig_last_error()) { fprintf(stderr,"exception at %d",n); return 1; }
        printf("%lld\\n",v);
    }
    return 0;
}
""")
    extra = ["--core-klib",klib] if klib else []
    dump=run(KZIG,"compile","Chars.kt","--sdk=core","--no-gc","--emit-header","--emit-index",
             "--dump-sdk","--dump-capabilities","-o","chars.zig",*extra,cwd=FOLDER)
    (FOLDER/"bindings.txt").write_text(dump)
    info=json.loads((FOLDER/"chars.kzig.json").read_text())
    check(not {"allocator","local-gc","shared-gc"}.intersection(info["capabilities"]),
          "a Unicode lookup unexpectedly allocated")
    check("static-table" in dump and "kotlin.text.binarySearchRange" in dump,"must reach the input tables")
    expected, differences = portable_oracle()
    for mode in modes:
        run(ZIG,"build-obj","chars.zig","-O",mode,"-j2","-femit-bin=chars.o",cwd=FOLDER)
        run(CC,"-Wall","-Wextra","-Werror","-std=c11","caller.c","chars.o","-o",mode,cwd=FOLDER)
        got=run(FOLDER/mode,cwd=FOLDER).splitlines()
        errors=[(i,x,y) for i,(x,y) in enumerate(zip(expected,got)) if x!=y]
        check(len(got)==len(expected) and not errors,(mode,len(got),len(errors),errors[:5]))
        print(f"PASS Unicode {mode}, {len(got)} code units, {differences} host JDK differences",flush=True)
    return dict(comparisons_per_mode=len(expected),jdk_differences=differences,sources=len(info["sdkBindings"]))


if __name__=="__main__":
    import sys
    exercise(*sys.argv[1:])
