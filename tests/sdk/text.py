"""UTF-16 storage, nullable strings, overloads and checked integral conversions."""
from probes import exercise as compare

DATA = r'''
val s=if(n<0) "😀\u0000aÉß中Σ" else "北京𝄞Iz\u0000Kä"
val start=if(n<0) 1 else 2
val end=s.length-1
'''

CASES = {
"slices": DATA+r"""
val x=s.substring(start, end)
val a=s.toCharArray()
val b=s.toCharArray(start,end)
val c=CharArray(s.length+2){'!'}
val d=s.toCharArray(c, 1, start, end)
if(c !== d) return -1
val y=b.concatToString()
val z=a.concatToString(start,end)
a.fill('#')
if(x!=y || z!=x || c.concatToString(1,1+x.length)!=x) return -2
return (s.substring(start).hashCode()*31 + z.hashCode())*31+c.contentHashCode()
""",
"compare": DATA+r"""
val a=if(n<0) "ÄBΣé" else "İABC"
val b=if(n<0) "äbςÉ" else "iABC"
val x:String?=if(n==1) null else a
var h=s.compareTo(a)
if (a.startsWith(b,ignoreCase=true)) h+=1
if (a.endsWith(b,true)) h+=2
if (a.startsWith(b,n,true)) h+=4
if (a.regionMatches(0,b,0,3,true)) h+=8
if (a.compareTo(b,true)==0) h+=16
if (a.equals(b,ignoreCase=true)) h+=32
if (x.equals(b,ignoreCase=false)) h+=64
if (a.startsWith('ä',true)) h+=128
if (b.endsWith('c',true)) h+=256
return h
""",
"interfaces": DATA+r"""
val view: CharSequence = s
val x: CharSequence?=if (n>0) " \u00a0 " else if(n==0) null else view
var h=view.lastIndex
if (x.isNullOrBlank()) h+=1
if (x.isNullOrEmpty()) h+=2
if (view.isNotBlank()) h+=4
if (view.isNotEmpty()) h+=8
if (view.regionMatches(start, view, start, end-start, true)) h+=16
if (view.startsWith(s)) h+=32
if (view.endsWith(s)) h+=64
return view.substring(start).hashCode()+h
""",
"range_errors": DATA+r"""
val a=CharArray(8){'#'}
var h=0
try { a.concatToString(-1,1) } catch (e:IndexOutOfBoundsException){ h+=1 }
try { a.concatToString(2,1) } catch (e:IllegalArgumentException){ h+=2 }
try { s.toCharArray(a,6,0,4) } catch(e:IndexOutOfBoundsException){ h+=4 }
try { s.toCharArray(-1,0) } catch(e:IndexOutOfBoundsException){ h+=8 }
try { s.substring(0, s.length+1) } catch(e:IndexOutOfBoundsException){ h+=16 }
return h*31+a.contentHashCode()
""",
"decimal":r"""
val s=when(n%7) {
    0 -> "123"
    1 -> "-2147483648"
    2 -> "9223372036854775807"
    3 -> "-9223372036854775809"
    4 -> "１２３"
    5 -> "+127"
    6 -> " 9"
    -1 -> "٣٣٣"
    -2 -> "2147483648"
    else -> "-"
}
var h=(s.toByteOrNull()?.toInt() ?: -10)
h=h*31+(s.toShortOrNull()?.toInt() ?: -20)
h=h*31+(s.toIntOrNull() ?: -30)
h=h*31+(s.toLongOrNull()?.hashCode() ?: -40)
h=h*31+try { s.toByte().toInt() } catch(e:NumberFormatException){-10}
h=h*31+try { s.toShort().toInt() } catch(e:NumberFormatException){-20}
h=h*31+try { s.toInt() } catch(e:NumberFormatException){-30}
h=h*31+try { s.toLong().hashCode() } catch(e:NumberFormatException){-40}
return h
""",
"radix":r"""
val s=if(n<0) "Ｆf" else if (n==0) "-80000000" else "19"
var h=0
for (r in 2..36) {
    h=h*31+(s.toIntOrNull(r) ?: -1)
    h=h*31+(s.toLongOrNull(r)?.hashCode() ?: -2)
    h=h*31+(s.toByteOrNull(r)?.toInt() ?: -3)
    h=h*31+(s.toShortOrNull(r)?.toInt() ?: -4)
    h=h*31+try { s.toInt(r) } catch(e:NumberFormatException){-1}
    h=h*31+try { s.toLong(r).hashCode() } catch(e:NumberFormatException){-2}
    h=h*31+try { s.toByte(r).toInt() } catch(e:NumberFormatException){-3}
    h=h*31+try { s.toShort(r).toInt() } catch(e:NumberFormatException){-4}
    h=h*31+(s[0].digitToIntOrNull(r) ?: -5)
    h=h*31+try { s[0].digitToInt(r) } catch(e:IllegalArgumentException){-5}
}
return h+try { s.toIntOrNull(n) ?: -7 } catch(e:IllegalArgumentException){-8}
""",
}

def exercise(klib=None,modes=("Debug","ReleaseFast"),cases=CASES):
    return compare("text",cases,klib=klib,modes=modes)

if __name__=="__main__":
    import sys
    exercise(*sys.argv[1:])
