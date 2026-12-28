"""All comparison overloads, custom ordering and first-wins ties."""
from arrays import combine
from probes import exercise as compare

SUPPORT="""
data class Ranked(val score: Int, val serial: Int): Comparable<Ranked> {
    override fun compareTo(other: Ranked): Int = score.compareTo(other.score)
}

class ReverseRank(val score: Int, val serial: Int): Comparable<ReverseRank> {
    override fun compareTo(other: ReverseRank): Int = other.score.compareTo(score)
}

fun <T:Comparable<T>> extreme(a: T,b: T): T = maxOf(a,b)
"""

def cases():
    result={}
    for t in ["Byte","Short","Int","Long","Float","Double"]:
        expr="" if t=="Int" else ".to"+t+"()"
        args=", ".join(f"({x})"+expr for x in ["n","1","-1","n-3","2"])
        result["many_"+t]=combine([], [f"minOf({args})",f"maxOf({args})"])
    result["floating"]=combine([],[
        "minOf(n.toDouble(), 1.0, 0.0, Double.NaN)", "maxOf(n.toFloat(), Float.NaN, 0f, 1f)",
        "minOf(1.0, 0.0, 1.0, -0.0)", "maxOf(-1.0, -0.0, -1.0, 0.0)"
    ])
    result["strings"]=combine(['val a=if(n<0)"α" else "abc"', 'val b="abcd"'],[
        'minOf(a,b)','maxOf(a,b)','maxOf(a,b,"x")','minOf(a,b,"x")',
        'minOf(a,b,"x","β")','maxOf(a,b,"x","β")','extreme(a,b)'
    ])
    for t in ["Ranked","ReverseRank"]:
        result[t]=combine([f"val a={t}(n,1)",f"val b={t}(0,2)",f"val c={t}(n,3)",f"val d={t}(-1,4)"],
             [f"{m}({a}).serial" for m in ("minOf","maxOf") for a in ["a,b","a,b,c","a,b,c,d"]] +
             ["extreme(a,c).serial"])
    return result


def exercise(klib=None,modes=("Debug","ReleaseFast")):
    return compare("extrema",cases(),SUPPORT,klib=klib,modes=modes,
                   required=["kotlin.comparisons.minOf<","kotlin.comparisons.maxOf<","vararg kotlin.IntArray"])
