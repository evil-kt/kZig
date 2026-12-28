"""Executable Core contracts for all array factories and nullable string conversion."""
from probes import exercise as compare

CASES = {
"primitives":"""
var h=intArrayOf(n,2).contentHashCode()
h = h*31+byteArrayOf(n.toByte()).contentHashCode()
h = h*31+longArrayOf(n.toLong()).contentHashCode()
h = h*31+doubleArrayOf(n.toDouble()).contentHashCode()
h = h*31+floatArrayOf(n.toFloat()).contentHashCode()
h = h*31+shortArrayOf(n.toShort()).contentHashCode()
h = h*31+charArrayOf(n.toChar()).contentHashCode()
h = h*31+booleanArrayOf(n>0).contentHashCode()
return h
""",
"empty":"""
val a=emptyArray<Int>()
val b=arrayOfNulls<Int>(4)
if (a.size!=0 || b[3]!=null || intArrayOf().size!=0) return -1
b[1]=n
return b.contentHashCode()
""",
"spread":"""
val v=intArrayOf(n,2)
var z=0
val a=intArrayOf(++z, *v.also { z++ }, ++z, *v)
val b=intArrayOf(*v)
v[0]=42
return a.contentHashCode()+b[0]+z
""",
"generic":"""
val a=arrayOf(Item(n),Item(2))
val b=arrayOf(Item(4),*a,Item(n+1))
val source=arrayOfNulls<Item>(3)
source[1]=b[3]
return b.contentHashCode()+(source[1]?.x ?: 0)
""",
"stringify":"""
val a:String?=if(n<0) null else "s"
val b:Any?=if(n==0) null else n
return (a+b).hashCode()+b.toString().hashCode()
""",
"user_vararg":"""
val a=intArrayOf(n,n+1)
val b=collect(*a)
b[0]=42
return collect(1,*a,3).sum()+a[0]+b.sum()+collect().size
"""
}


def exercise(klib=None,modes=("Debug","ReleaseFast")):
    return compare("factories", CASES, "data class Item(val x:Int)\nfun collect(vararg xs:Int):IntArray=xs",
                   klib=klib,modes=modes,required=["kotlin.intArrayOf","kotlin.arrayOf","kotlin.emptyArray","kotlin.arrayOfNulls"])


if __name__=="__main__":
    import sys
    exercise(*sys.argv[1:])
