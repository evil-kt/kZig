"""JVM/C comparison for numeric Core functions. Input transport preserves the raw bits."""
import math, struct, random, json
from run import OUT, KZIG, CC, ZIG, check, run, compile_jvm


# Typed input expressions; report exact comparison unless an elementary function
# may have a different final rounding from the host JVM.
def operations():
    expressions={}
    def add(name, code, tol=0):
        assert name not in expressions
        expressions[name]=(code,tol)
    for t in ["Byte","Short","Int","Long"]:
        cast="" if t=="Long" else f".to{t}()"
        x,y=f"a{cast}",f"b{cast}"
        for op in ["countOneBits","countLeadingZeroBits","countTrailingZeroBits","takeHighestOneBit","takeLowestOneBit"]:
            add(f"{t}_{op}",f"{x}.{op}().toLong()")
        for op in ["rotateLeft","rotateRight"]:
            add(f"{t}_{op}",f"{x}.{op}(b.toInt()).toLong()")
        for op in ["minOf","maxOf"]:
            add(f"{t}_{op}",f"{op}({x},{y}).toLong()")
            add(f"{t}_{op}3",f"{op}({x},{y},(1){cast}).toLong()")
        if t in ("Int","Long"):
            for op in ["min","max"]:add(f"{t}_{op}",f"{op}({x},{y}).toLong()")
            add(f"{t}_abs",f"abs({x}).toLong()")
            for prop in ["sign","absoluteValue"]:add(f"{t}_{prop}",f"{x}.{prop}.toLong()")
    for t in ["Float","Double"]:
        w=32 if t=="Float" else 64
        x,y=(f"{t}.fromBits({v}{'.toInt()' if w==32 else ''})" for v in ["a","b"])
        def fp(name, expression, tol=0):
            add(t+"_"+name,"("+expression+").toBits().toLong()",tol)
        for op in ["toBits","toRawBits"]:
            add(f"{t}_{op}",f"{x}.{op}().toLong()")
        for op in ["isFinite","isInfinite","isNaN"]:
            add(f"{t}_{op}",f"if ({x}.{op}()) 1L else 0L")
        add(f"{t}_compare",f"{x}.compareTo({y}).toLong()")
        for op in "sin cos tan asin acos atan sinh cosh tanh asinh acosh atanh sqrt exp expm1 ln log10 log2 ln1p ceil floor truncate round abs sign cbrt".split():
            fp(op,f"{op}({x})",0 if op in ("sqrt","ceil","floor","truncate","round","abs","sign") else 4)
        for op in ["min","max","minOf","maxOf","atan2","log","hypot"]:
            fp(op,f"{op}({x},{y})",4 if op in ("atan2","log","hypot") else 0)
        for op in ["minOf","maxOf"]:
            fp(op+"3",f"{op}({x},{y},1.0{'f' if w==32 else ''})")
        fp("pow",f"{x}.pow({y})",4)
        fp("powInt",f"{x}.pow(b.toInt())",4)
        fp("withSign",f"{x}.withSign({y})")
        fp("withSignInt",f"{x}.withSign(b.toInt())")
        fp("absProp",f"{x}.absoluteValue")
        fp("signProp",f"{x}.sign")
        for op in ("roundToInt","roundToLong"):
            add(f"{t}_{op}",f"try {{ {x}.{op}().toLong() }} catch (e: IllegalArgumentException) {{ -912345678901234L }}")
        if w==64:
            fp("ulp",f"{x}.ulp")
            fp("nextUp",f"{x}.nextUp()")
            fp("nextDown",f"{x}.nextDown()")
            fp("nextTowards",f"{x}.nextTowards({y})")
    return expressions

def raw(n,width):
    return int.from_bytes(struct.pack(">d" if width==64 else ">f",n),"big",signed=True)

def inputs():
    rng=random.Random(25190)
    integers=[0,1,-1,31,32,33,63,64,65,-64,-32,-16,-7,8,16,127,255,256,32767,65535,
              -(2**31),2**31-1,-(2**63),2**63-1,0x0102030405060708,0x5555555555555555]
    pairs=[(x,y) for x in integers for y in [0,1,-1,31,32,63,-64,65,-(2**31),2**31-1]]
    for width in (32,64):
        values=[0.,-0.,1.,-1.,2.,-2.,0.5,-0.5,1.5,-1.5,2.5,-2.5,math.pi,math.inf,-math.inf,math.nan,
                2.**24+2,2.**52+1,2.**31,-2.**31,2.**63,-2.**63]
        special=[raw(i,width) for i in values]+[raw(.5,width)-1,raw(-.5,width)-1,
                 raw(math.inf,width)-1,raw(-math.inf,width)-1,1,2,raw(math.nan,width)+125]
        pairs.extend((v,w) for v in special for w in [raw(n,width) for n in (0.,-0.,1.,-1.,2.,math.nan,math.inf,-math.inf)])
        pairs.extend((raw(rng.uniform(-4,4),width),raw(rng.uniform(-3,3),width)) for _ in range(100))
    return list(dict.fromkeys(pairs))

def sources(ops, folder):
    defs=['fun sdk_'+n+'(a: Long, b: Long): Long = '+expr for n,(expr,_) in ops.items()]
    (folder/"Numbers.kt").write_text("import kzig.CExport\nimport kotlin.math.*\n"+"\n".join("@CExport "+d for d in defs)+"\n")
    oracle=["import kotlin.math.*",*defs, "fun main() {", "  while(true) {",
            '    val row=readlnOrNull()?.split(" ") ?: break', "    val a=row[0].toLong()",
            "    val b=row[1].toLong()"]
    oracle.extend("    println(sdk_"+name+"(a,b))" for name in ops)
    (folder/"NumbersJvm.kt").write_text("\n".join(oracle+["  }","}"])+"\n")
    calls=['#include "numbers.h"', '#include <stdio.h>', '#include <inttypes.h>', 'int main(void) {',
           'int64_t a,b;', 'while (scanf("%" SCNd64 " %" SCNd64, &a,&b)==2) {']
    for n in ops:
        calls.append(f'printf("%" PRId64 "\\n",sdk_{n}(a,b)); if (kzig_last_error()) return 1;')
    (folder/"numbers.c").write_text("\n".join(calls+["}","return 0;","}"])+"\n")

def ulps(x,y,width):
    mask=(1<<width)-1
    def real(v):
        return struct.unpack(">d" if width==64 else ">f",(v&mask).to_bytes(width//8,"big"))[0]
    a,b=real(x),real(y)
    if not math.isfinite(a) or not math.isfinite(b) or a==0 or b==0 or (a<0)!=(b<0):
        return 10**24
    return abs(x-y)

def exercise(klib=None,modes=("Debug","ReleaseFast")):
    return compare_numbers("numbers", operations(), inputs(), klib, modes)


def compare_numbers(group, ops, pairs, klib, modes):
    folder=OUT/group
    folder.mkdir(exist_ok=True,parents=True)
    data="".join(f"{x} {y}\n" for x,y in pairs)
    (folder/"inputs.txt").write_text(data)
    sources(ops, folder)
    flags=["--core-klib",klib] if klib else []
    dump=run(KZIG,"compile","Numbers.kt","--sdk=core","--emit-index","--dump-sdk","--emit-header","-o","numbers.zig",*flags,cwd=folder)
    (folder/"bindings.txt").write_text(dump)
    info=json.loads((folder/"numbers.kzig.json").read_text())
    print(group,"SDK bindings",len(info["sdkBindings"]))
    expected=compile_jvm(folder/"NumbersJvm.kt","NumbersJvmKt",data)
    (folder/"jvm.txt").write_text(expected)
    wanted=expected.splitlines()
    check(len(wanted)==len(pairs)*len(ops),"numeric oracle size")
    names=list(ops)
    results={}
    for mode in modes:
        run(ZIG,"build-obj","numbers.zig","-O",mode,"-j2","-femit-bin=numbers.o",cwd=folder)
        run(CC,"-O2","-Wall","-Werror","-std=c11","numbers.c","numbers.o","-lm","-o",mode,cwd=folder)
        observed=run(folder/mode,cwd=folder,stdin=data)
        (folder/(mode+".txt")).write_text(observed)
        actual=observed.splitlines()
        check(len(actual)==len(wanted),"numeric result size")
        distances={}
        errors=[]
        for i,(a,b) in enumerate(zip(wanted,actual)):
            if a==b:continue
            j,k=divmod(i,len(names))
            name=names[k]
            tolerance=ops[name][1]
            diff=ulps(int(a),int(b),32 if name.startswith("Float_") else 64) if tolerance else None
            if diff is None or diff>tolerance:
                errors.append((name,pairs[j],a,b,diff))
            else:
                distances[name]=max(distances.get(name,0),diff)
        (folder/(mode+"-errors.json")).write_text(json.dumps(errors,indent=1)+"\n")
        check(not errors,f"{mode}: {len(errors)} mismatches: {errors[:3]}")
        results[mode]=dict(comparisons=len(actual),ulp_maxima=distances)
        print("PASS",group,mode,len(actual),"numeric outputs",len(ops),"operations")
    return dict(functions=len(ops),inputs=len(pairs),results=results,comparisons_per_mode=len(ops)*len(pairs),
                sources=len(info["sdkBindings"]))

if __name__=="__main__":
    import sys
    exercise(*sys.argv[1:])
