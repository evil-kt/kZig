"""Iterator identity, array/list adapters and common Iterable algorithms."""
from probes import exercise as compare

SUPPORT = """
class Cell(var n:Int)
private fun iterableOf(n:Int): Iterable<Int> = listOf(n, 1, 2, n)
private fun cells(n: Int): Iterator<Cell> {
    val values=Array(3){ Cell(it+n) }
    return values.iterator()
}
"""

CURSORS = {
"iterator":"""
val a = intArrayOf(n,4,5)
val it = a.iterator()
val same = it
var s=it.nextInt()
s=s*31 + same.next()
if (!it.hasNext()) return -1
s=s*31+it.nextInt()
if (same.hasNext()) return -2
return try { it.nextInt() } catch(e:NoSuchElementException){ s }
""",
"previous":"""
val a = listOf(n, 5, 6)
val it = a.listIterator(2)
var h=it.previousIndex()
h=h*31+it.previous()
h=h*31+it.nextIndex()
h=h*31+it.next()
h=h*31+it.next()
if (it.hasNext() || !it.hasPrevious()) return -1
try { a.listIterator(4) } catch(e:IndexOutOfBoundsException){h+=32}
return h
""",
"keep":"""
val it = cells(n)
var h=0
while(it.hasNext()) {
    val p=it.next()
    val q=Cell(p.n+1)
    h=h*31+q.n
}
return h
""",
"aliases":"""
val xs=mutableListOf(n, 4, n)
val it=xs.iterator()
xs[0]=n+1
val h=it.next()*31+it.next()
return h*31+xs.indexOf(n)+xs.lastIndexOf(n)+if (xs.contains(n)) 100 else 0
""",
"interface":"""
val xs=iterableOf(n)
val ix=xs.iterator()
var h=0
while (ix.hasNext()) h=h*31+ix.next()
return h
"""
}


ALGORITHMS = {
"collections":"""
val xs=iterableOf(n)
val ys=xs.filter { it > 0 }.mapIndexed { i,x -> x+i }
val zs=xs.map { it*2 }.filterNot { it==2 }
val a=ys.toIntArray()
val b=zs.toIntArray()
return a.contentHashCode()*31 + b.sum() + xs.sum()
""",
"lookup":"""
val xs=iterableOf(n)
val ys=xs.toList()
val x=xs.first()
val y=ys.last()
val a=xs.firstOrNull { it>n } ?: -77
val b=ys.lastOrNull { it>n } ?: -88
val c=ys.indexOfLast { it<n }
val d=xs.indexOfFirst { it>n }
return (((a*31+b)*31+c)*31+d)*31+x+y+ys.lastIndex
""",
"predicates":"""
val xs=iterableOf(n)
var h=0
if (xs.any()) h+=1
if (xs.none()) h+=2
if (xs.all { it>=0 }) h+=4
if (xs.any { it==1 }) h+=8
if (xs.none { it<0 }) h+=16
return h+xs.count { it>0 }*31+xs.count()
""",
"folds":"""
val xs=iterableOf(n)
val ys=xs.toMutableList()
var h=xs.reduce { a,b -> a*31+b }
h=h*31+xs.foldIndexed(n) { i,a,b -> i+a*13+b }
h=h*31+ys.foldRight(n) { x,r -> x+r*5 }
h=h*31+ys.reduceRightIndexed { i,a,b -> i+a+b*7 }
return h+ys.sumOf { it*it }
""",
"iteration":"""
val xs=iterableOf(n)
var h=0
xs.onEach { h=h*31+it }.forEachIndexed { i,e-> h=h*3+i+e }
return h+xs.dropWhile { it<2 }.size+xs.takeWhile { it<2 }.size
""",
"conversions":"""
val xs=iterableOf(n)
val a=xs.toMutableList()
a.add(4)
val z=intArrayOf(1,2,n)+a
val ys=xs.toList()
return z.contentHashCode()+ys.elementAtOrElse(n){ -42 } + (xs.elementAtOrNull(n) ?: -33)
""",
"views":"""
val a=mutableListOf(1,2,n)
val b=a.asReversed()
val c=b.toMutableList()
a[0]=n+1
return b.sum()+c.first()+c.last()+c.toIntArray().contentHashCode()
""",
"boxes":"""
val a=listOf(Cell(1),Cell(n),Cell(3))
val values=a.map { it.n }
val first=a.first()
val last=a.last()
return first.n + last.n + values.sum()
"""
}


def exercise(klib=None,modes=("Debug","ReleaseFast")):
    return compare("collections", CURSORS | ALGORITHMS, SUPPORT, klib=klib,modes=modes,
                   required=["collections.mapTo","collections.sum","collections.first","collections.reduce"])


if __name__=="__main__":
    import sys
    exercise(*sys.argv[1:])
