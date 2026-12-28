"""Cover all four widths, including conversion via a signed carrier and text."""
import math
import random
from numeric import compare_numbers, raw


def operations():
    ops={}
    def put(name,expression):
        assert name not in ops
        ops[name]=(expression,0)
    base="((b.toInt() and 31)+2)"
    for u in ["UByte","UShort","UInt","ULong"]:
        x,y=f"a.to{u}()",f"b.to{u}()"
        for signed in ["Byte","Short","Int","Long"]:
            put(u+"_from"+signed,f"a.to{signed}().to{u}().toLong()")
        put(u+"_hash",f"{x}.hashCode().toLong()")
        put(u+"_add",f"({x}+{y}).toLong()")
        put(u+"_sub",f"({x}-{y}).toLong()")
        put(u+"_mul",f"({x}*{y}).toLong()")
        put(u+"_cmp",f"if ({x}<{y}) -1L else if ({x}=={y}) 0L else 1L")
        for op, symbol in [("divide","/"),("rem","%")]:
            put(u+"_"+op,f"try {{ ({x} {symbol} {y}).toLong() }} catch(e:ArithmeticException) {{ -42L }}")
        for op in ["and","or","xor"]:
            put(u+"_"+op,f"({x} {op} {y}).toLong()")
        put(u+"_inv",f"{x}.inv().toLong()")
        put(u+"_decimal",f"{x}.toString().hashCode().toLong()")
        put(u+"_radix",f"{x}.toString({base}).hashCode().toLong()")
        put(u+"_roundtrip",f"{x}.toString({base}).to{u}({base}).toLong()")
        put(u+"_parse",f"try {{ a.toString().to{u}().toLong() }} catch(e:NumberFormatException) {{ -101L }}")
        put(u+"_parseOrNull",f"a.toString().to{u}OrNull()?.toLong() ?: -98L")
        put(u+"_overflow",f"({x}.toString() + \"0\").to{u}OrNull()?.toLong() ?: -3L")
        if u in ("UInt","ULong"):
            for op in ("shl","shr"):
                put(u+"_"+op,f"({x} {op} b.toInt()).toLong()")
            put(u+"_toDouble",f"{x}.toDouble().toBits()")
            put(u+"_toFloat",f"{x}.toFloat().toBits().toLong()")
            put(u+"_fromDouble",f"Double.fromBits(a).to{u}().toLong()")
            put(u+"_fromFloat",f"Float.fromBits(a.toInt()).to{u}().toLong()")
    for signed in ["Byte","Short","Int","Long"]:
        put(signed+"_radix",f"a.to{signed}().toString({base}).hashCode().toLong()")
    put("u16char","Char(a.toUShort()).code.toLong()")
    put("zeroExtend","a.toUInt().toULong().toLong()")
    return ops


def inputs():
    rng=random.Random(25004)
    limits=[0,1,-1,2,-2,127,128,255,256,32767,32768,65535,65536,2**31-1,-2**31,
            2**32-1,2**32,-2**32,-2**63,2**63-1,2**63-2,-2**63+1]
    pairs=[(x,y) for x in limits for y in [0,-1,1,2,15,31,32,63,-2**63,2**63-1]]
    pairs += [(rng.randint(-2**63,2**63-1),rng.randint(-2**63,2**63-1)) for _ in range(96)]
    for width in (32,64):
        for f in [0.,-0.,1.,-1.,0.5,3.14,-3.14,2.0**31,2.0**32,2.0**63,2.0**64,math.inf,-math.inf,math.nan]:
            bits=raw(f,width)
            pairs.extend((v, 7) for v in [bits-1,bits,bits+1] if -2**63 <= v < 2**63)
    return list(dict.fromkeys(pairs))


def exercise(klib=None,modes=("Debug","ReleaseFast")):
    return compare_numbers("unsigned",operations(),inputs(),klib,modes)


if __name__=="__main__":
    import sys
    exercise(*sys.argv[1:])
