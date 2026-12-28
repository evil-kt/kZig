"""Array algorithms, primitive and generic storage and inline control flow."""
from probes import exercise as compare

KINDS = ["Int", "Byte", "Short", "Long", "Float", "Double", "Char", "Boolean", "Generic"]


def generator(t):
    if t == "Generic": return "Array(6) { (n + it) % 3 }"
    element = {"Int":"it", "Char":"it.toChar()", "Boolean":"it % 2 != 0"}.get(t, "it.to"+t+"()")
    return t+"Array(6) { "+element.replace("it", "((n + it) % 3)")+" }"


def combine(lines, expressions):
    lines = [*lines, "var h=1"]
    for expr in expressions:
        lines.append(f"h = h * 31 + ({expr}).hashCode()")
    return "\n".join(lines+["return h"])


def arrays(kinds=KINDS):
    cases = {}
    for t in kinds:
        start = "val a=" + generator(t)
        cases["copy_"+t] = combine([start, """
val b=a.copyOf()
if (b === a) return -20
a.copyInto(a, 1, 0, 5)
a.copyInto(a, 0, 2, 6)
b.copyInto(a, 2, 1, 4)
b.fill(a[1], 0, 2)
val c=b.copyOfRange(1, 5)
val d=c + a + b[0]
val e=d.copyOf(14)
val f=a.copyOf(2)
val g=b.copyOf()
if (a.copyInto(g) !== g || !a.contentEquals(g)) return -10
if (a.copyInto(g, 6, 1, 1) !== g) return -11
g.fill(b[0])
g.reverse()
"""], ["a.contentHashCode()", "b.contentHashCode()", "c.contentHashCode()", "d.contentHashCode()",
       "e.contentHashCode()", "f.contentHashCode()", "g.contentHashCode()", "a.contentEquals(b)"] +
       ([] if t=="Generic" else ["a.reversedArray().contentHashCode()", "c.toTypedArray().contentHashCode()"]))
        cases["lookup_"+t] = combine([start, "val x=a[1]"], [
            "a.lastIndex", "a.first()", "a.last()", "a.first { it==x }", "a.last { it==x }",
            "a.indexOfFirst { it==x }", "a.indexOfLast { it==x }", "a.elementAt(1)",
            "a.elementAtOrElse(n) { a[0] }", "a.getOrElse(n) { a[0] }",
            "a.getOrNull(n) ?: a[3]", "a.elementAtOrNull(n) ?: a[4]",
            "a.firstOrNull { it!=x } ?: x", "a.lastOrNull { it!=x } ?: x",
            "a.find { it==x } ?: x", "a.findLast { it!=x } ?: x", "a.singleOrNull { it==x } ?: x",
            "a.count { it==x }", "a.all { it!=x }", "a.any { it==x }", "a.none { it==x }",
            "a.copyOfRange(0,1).single { true }"
        ] + ([] if t in ("Float","Double") else ["a.indexOf(x)", "a.lastIndexOf(x)", "a.contains(x)"]))
        cases["fold_"+t] = combine([start], [
            "a.fold(n){ v, e -> v*3 + e.hashCode() }", "a.foldRight(n){ e, v -> v*3 + e.hashCode() }",
            "a.foldIndexed(n){ i,v,e -> v*3 + i + e.hashCode() }",
            "a.foldRightIndexed(n){ i,e,v -> v*3 + i + e.hashCode() }",
            "a.reduce { x,y -> if (x==a[0]) y else x }", "a.reduceRight { x,y -> if (y==a[0]) x else y }",
            "a.reduceOrNull { _,y -> y } ?: a[0]", "a.reduceRightOrNull { x,_ -> x } ?: a[1]",
            "a.reduceIndexed { i,x,y -> if(i==2) y else x }",
            "a.reduceRightIndexed { i,x,y -> if(i==3) x else y }",
            "a.reduceIndexedOrNull { i,x,y -> if(i==4) y else x } ?: a[0]",
            "a.reduceRightIndexedOrNull { i,x,y -> if(i==1) x else y } ?: a[0]",
            "a.sumOf { it.hashCode() }", "a.sumOf { it.hashCode().toLong() }", "a.sumOf { it.hashCode().toDouble() }"
        ])
        cases["map_"+t] = combine([start, """
var total=0
a.onEach { total+=it.hashCode() }.onEachIndexed { i,e -> total=total*31+i+e.hashCode() }
a.forEach { total+=it.hashCode() }
a.forEachIndexed { i,e -> total+=i+e.hashCode() }
val x=a[0]
"""], ["total", "a.filter { it==x }.size", "a.filterNot { it==x }.size", "a.filterIndexed { i,e -> i>0 && e==x }.size",
       "a.map { it.hashCode() }[1]", "a.mapIndexed { i,e -> i+e.hashCode() }[4]", "a.dropWhile { it==x }.size"] +
       ([] if t=="Generic" else ["a.takeWhile { it!=a[1] }.size"]))
    return cases


def exercise(klib=None, modes=("Debug", "ReleaseFast"), kinds=KINDS):
    return compare("arrays", arrays(kinds), klib=klib, modes=modes,
                   required=["collections.copyInto", "collections.copyOfRange", "collections.any",
                             "collections.reduce", "collections.mapIndexedTo", "collections.contentEquals"])


if __name__=="__main__":
    import sys
    exercise(*sys.argv[1:])
