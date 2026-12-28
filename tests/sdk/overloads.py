"""Independent probes for overloads a common sample would otherwise miss."""
from arrays import KINDS, generator, combine
from probes import exercise as compare


def operations():
    result = {}
    for t in KINDS:
        first = ["val a="+generator(t), "a.reverse(1,5)"]
        terms = ["a.contentHashCode()"]
        if t!="Generic":
            first.append("val xs=a.toMutableList()")
            terms.extend([f"xs.to{t}Array().contentHashCode()", "(a+xs).contentHashCode()"])
            if t not in ("Boolean","Char"):
                terms.extend(["xs.sum()", "xs.average()"])
        result["reverse_"+t]=combine(first,terms)
    setup = [
        "val ys=listOf(n,2,3,n,9)", "val xs:Iterable<Int> = ys",
        "val one=listOf(n)", "val lone:Iterable<Int> = one"
    ]
    result["lookup"]=combine(setup, [
        "ys.indexOfFirst { it==n }", "xs.indexOfLast { it==n }", "ys.getOrElse(n){ -10 }",
        "ys.elementAtOrNull(n) ?: -22", "xs.find { it>n } ?: -1", "xs.findLast { it<n } ?: -2",
        "ys.findLast { it>n } ?: -3", "xs.first { it==n }", "xs.firstOrNull() ?: -4",
        "ys.firstOrNull() ?: -5", "xs.lookup(n)", "ys.lookup(n)", "xs.last()",
        "xs.last { it==n }", "ys.last { it==n }", "xs.lookupLast(n)", "ys.lookupLast(n)",
        "xs.lastOrNull() ?: -6", "ys.lastOrNull() ?: -7", "xs.lastOrNull { it==n } ?: -8",
        "lone.single()", "one.single()", "lone.single { it==n }", "lone.singleOrNull() ?: -9",
        "one.singleOrNull() ?: -10", "lone.singleOrNull { it==n } ?: -11",
        "ys.component3()", "ys.component4()", "ys.component5()", "xs.contains(n)",
        "ys.count()", "ys.isNotEmpty()"
    ])
    result["reduce"]=combine(setup+["var z=0", "xs.forEach { z+=it }", "ys.onEachIndexed { i,e -> z=z*7+i+e }"], [
        "z", "ys.filterIndexed { i,e -> i<2 && e==n }.size", "xs.sumOf { it.toLong() }",
        "xs.sumOf { it.toDouble() }","xs.fold(n){ x,y -> x+y }",
        "ys.foldRightIndexed(n){ i,x,y -> i+x-y }",
        "xs.reduceIndexed { i,x,y -> i+x*11+y }", "xs.reduceIndexedOrNull { i,x,y -> i-x+y } ?: -1",
        "xs.reduceOrNull { x,y -> x-y } ?: -2", "ys.reduceRight { x,y -> x*7+y }",
        "ys.reduceRightIndexedOrNull { i,x,y -> i+x-y } ?: -3", "ys.reduceRightOrNull { x,y -> x-y } ?: -4",
    ])
    result["texts"]=combine([
        "val a=charArrayOf('a', 'Z', '0', n.toChar())", "val s:CharSequence=String(a)",
        "val x:CharSequence=String(a,1,2)"
    ], ["s.length", "x.length", "x.isEmpty()", "s.startsWith(x,1,true)", "'8'.digitToInt()", "Char(n and 65535).code"])
    return result


def exercise(klib=None,modes=("Debug","ReleaseFast")):
    return compare("overloads",operations(),"""import kotlin.collections.indexOf as lookup
import kotlin.collections.lastIndexOf as lookupLast""",klib=klib,modes=modes)


if __name__=="__main__":
    import sys
    exercise(*sys.argv[1:])
