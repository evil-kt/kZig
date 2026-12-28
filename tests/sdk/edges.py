"""Aliasing, nullable elements, bounds, exceptions and returns from inline calls."""
from probes import exercise as compare

SUPPORT = """
data class PairValue(val a:Int, val b:Long)
class Owner(var n:Int)
data class Handle(val owner:Owner, val weight:Int)

inline fun IntArray.withFinally(test:(Int)->Boolean, cleanup:()->Unit):Int {
    try {
        for (item in this) if (test(item)) return item
    } finally { cleanup() }
    return 77
}
"""

CASES = {
"bounds":"""
val a=intArrayOf(n,2,3,4)
val b=intArrayOf(1,5,7,8)
var bits=0
try { a.copyInto(b, 1) } catch(e:IndexOutOfBoundsException) { bits+=1 }
try { a.copyInto(b, 0, -1, 1) } catch(e:IndexOutOfBoundsException) { bits+=2 }
try { a.copyOfRange(2,5) } catch(e:IndexOutOfBoundsException) { bits+=4 }
try { a.copyOfRange(3,2) } catch(e:IllegalArgumentException) { bits+=8 }
try { a.fill(1, -1,2) } catch(e:IndexOutOfBoundsException) { bits+=16 }
try { a.fill(2, 3,2) } catch(e:IllegalArgumentException) { bits+=32 }
return bits*31 + b.contentHashCode()*13 + a.contentHashCode()
""",
"empty":"""
val a=IntArray(0)
var bits=0
try { a.first() } catch(e:NoSuchElementException) { bits+=1 }
try { a.last() } catch(e:NoSuchElementException) { bits+=2 }
try { a.single() } catch(e:NoSuchElementException) { bits+=4 }
try { a.reduce { x,y-> x+y } } catch(e:UnsupportedOperationException) { bits+=8 }
try { a.reduceRight { x,y-> x-y } } catch(e:UnsupportedOperationException) { bits+=16 }
if (a.reduceOrNull { x,y-> x+y } == null) bits+=32
if (a.indexOfLast { true } == -1 && a.lastIndex == -1) bits+=64
return bits+n
""",
"nullable":"""
val a:Array<Int?> = arrayOf(null, n, null)
val b=a.copyOf(6)
val c=Array<Int?>(6){ null }
a.copyInto(c)
val d=if(n>0) a else null
if (!b.contentEquals(c)) return -1
if (!d.contentEquals(if (n>0) a else null)) return -2
return d.contentHashCode() + b.indexOf(null) + b.lastIndexOf(null)
""",
"floats":"""
val d=Double.fromBits(0x7ff8000000000000L+n.toLong()*0L+1L)
val a=doubleArrayOf(d,0.0)
val b=doubleArrayOf(Double.NaN,-0.0)
val c=arrayOf(d,0.0)
val e=arrayOf(Double.NaN,-0.0)
var h=a.contentHashCode()+b.contentHashCode()
if (a.contentEquals(b)) h+=1
if (a.contentEquals(a.copyOf())) h+=2
if (c.contentEquals(e)) h+=4
if (c.contentEquals(c.copyOf())) h+=8
if (e.indexOf(Double.NaN)==0) h+=16
if (e.indexOf(0.0)==-1) h+=32
if (c.contentEquals(arrayOf(Double.NaN,-0.0))) h+=64
return h
""",
"primitive":"""
val d = if (n>0) Double.NaN else -0.0
val x: Double? = if (n==0) null else d
val y: Double? = if (n==0) null else 0.0
var h=0
if (d==d) h+=1
if (d==0.0) h+=2
if (x==x) h+=4
if (x==y) h+=8
if (d.equals(d)) h+=16
if (d.equals(0.0)) h+=32
return h
""",
"records":"""
val a=Array(5){PairValue(n+it,(n-it).toLong())}
val b=a.copyOf()
b.copyInto(b,1,0,4)
a.copyInto(b, 0, 2, 4)
val c=b.copyOf(7)
if (c[6]!=null) return -1
return b.contentHashCode() + (c[3]?.a ?: 0)
""",
"owners":"""
val a=Array(5){ Owner(it+n) }
val b=a.copyOf()
b[0].n++
b.copyInto(a, 1, 0, 4)
val c=a.copyOf(8)
if (c[6]!=null || a[1] !== b[0]) return -1
return (c[0]?.n ?: -100) + a[0].n
""",
"handles":"""
val a=Array(5){Handle(Owner(n+it),n)}
val b=a.copyOf()
b[1].owner.n++
a.copyInto(b,1,0,4)
val c=b.copyOfRange(1,4)
return c[1].owner.n + c[2].weight + a[1].owner.n
""",
"early":"""
var count=0
val v=intArrayOf(1,2,3,4)
val x=v.firstOrNull {
    count++
    if (it < n) return@firstOrNull false
    it == n
} ?: 42
val y=v.withFinally({ it==n }) { count+=10 }
return (x+y)*100+count
""",
"nested":"""
val v=intArrayOf(1,2,3)
var s=0
val x=v.withFinally({ e -> v.withFinally({it*e==n}) { s++ } != 77 }) { s+=10 }
return x*100+s
""",
"ordering":"""
var times=0
val v=intArrayOf(n, n+1, n+2)
val dest=IntArray(4)
v.also { times++ }.copyInto(dest.also { times++ }, destinationOffset=1)
return dest.contentHashCode()+times
"""
}


def exercise(klib=None, modes=("Debug","ReleaseFast"), cases=CASES):
    return compare("edges", cases, SUPPORT, klib=klib, modes=modes)


if __name__=="__main__":
    import sys
    exercise(*sys.argv[1:])
