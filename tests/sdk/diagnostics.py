"""Prove that typed diagnostic values survive region teardown and rethrow."""
from probes import exercise as compare

CASES = {
    "copy": """
return arena(strict=true) {
    val a=intArrayOf(1,n,4)
    val b=a.copyOf()
    b.fill(n)
    b.sum()
}
""",
    "lookup": """
return arena(strict=true) {
    val v=intArrayOf(n,1,2,4)
    v.filter { it>0 }.map { it+1 }.sum()
}
""",
    "bounds": """
try {
    return arena(strict=true) { intArrayOf(n,1,2,4).copyOfRange(0, n).size }
} catch(e:IndexOutOfBoundsException) {
    return e.message?.hashCode() ?: -900
} catch(e:IllegalArgumentException) { return -32 }
""",
    "char": """
try { return arena(strict=true){ Char(n).code } }
catch(e:IllegalArgumentException){ return e.message?.hashCode() ?: -100 }
""",
    "rethrow": """
try {
    return try { arena(strict=true) { n.coerceIn(n+1,n-2) } }
    catch(e:IllegalArgumentException) { throw e }
} catch(e:Exception) {
    val s=e.message ?: return -100
    return (s+e.message).hashCode()
}
""",
    "static": """
try { return arena(strict=true) { intArrayOf().first() } }
catch(e:NoSuchElementException) { return e.message?.hashCode() ?: -1 }
""",
    "three": """
return try {
    arena(strict=true) {
        val a=intArrayOf(1, n, 2)
        a.reverse(-1, 3)
        a.sum()
    }
} catch(e:IndexOutOfBoundsException) {
    val text=e.message ?: return -100
    return if (text=="fromIndex: -1, toIndex: 3, size: 3") 1 else -2
}
"""
}
for t in ["Byte","Short","Long","Float","Double"]:
    CASES["range_"+t]=f"""
return try {{
    arena(strict=true) {{ n.to{t}().coerceIn((n+1).to{t}(), (n-2).to{t}()).toInt() }}
}} catch (e:IllegalArgumentException) {{ e.message?.hashCode() ?: -1 }}
"""


def exercise(klib=None,modes=("Debug","ReleaseFast")):
    return compare("diagnostics", CASES,klib=klib,modes=modes,flags=("--gc-stress","--stack-traces"),
                   jvm_prelude="inline fun <T> arena(strict:Boolean,block:()->T):T=block()",
                   required=["collections.copyOf","ranges.coerceIn","collections.checkRangeIndexes"])
