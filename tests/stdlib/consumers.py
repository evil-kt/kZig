"""Exercise real stdlib function bodies and distinguish them from recognized intrinsics.

For each single-declaration fixture, append one C entry. A second fixture adds
a call to a C marker in the selected function, leaving the caller unchanged.
The reference uses the released JVM library and only the generated callers.
"""
from pathlib import Path
from collections import Counter
import os, json, re, subprocess, tempfile, concurrent.futures, sys

ROOT, WORK = [Path(os.environ[k]) for k in ("SDK_INPUT", "SDK_WORK")]
SUITE = os.environ.get("KZIG_REUSE_SUITE", "consumers")
assert SUITE in ("consumers","helpers","relocated")
OUT = WORK / SUITE
OUT.mkdir(exist_ok=True)
JAVA = Path(os.environ["JAVA_HOME"]) / "bin" / "java"
CP = os.environ["SDK_CP"]
PROBE_CP = os.pathsep.join([str(WORK/"adapter"),str(WORK/"probe"),CP])
STDLIB = next(Path(p) for p in CP.split(os.pathsep) if Path(p).name == 'kotlin-stdlib-2.5.0.jar')
INPUTS = [-7, -3, -1, 0, 1, 2, 3, 4, 5, 7, 13, 20, 31, 42, 63, 95]

def read(name):
    return [json.loads(line) for line in (WORK / (name + ".jsonl")).open()]

def cast(value, type_):
    if type_=="Int": return value
    if type_=="Boolean": return f"({value} > 1)"
    if type_=="Char": return f"({value} + 65).toChar()"
    return f"({value}).to{type_}()"

def scalar(name, typ):
    if typ.endswith("?"): return scalar("("+name+" ?: "+cast('0',typ[:-1])+")",typ[:-1])
    if typ=="Boolean": return f"if ({name}) 1 else 0"
    if typ=="Char": return name+".code"
    if typ=="Int": return name
    return name+".toInt()"

def array_test(t):
    name, r, args, typ = t['name'], t['receiver'],t['params'],t['result']
    if r.startswith("Array<out "): item=r[10:-1]
    elif r.endswith("Array"): item=r[:-5]
    else: return
    if item=="T": item="Int"
    if item not in ("Byte","Short","Int","Long","Float","Double","Boolean","Char"): return
    generic = r=="Array<out T>"
    factory = "arrayOf" if r.startswith('Array<') else r[:1].lower()+r[1:]+"Of"
    values=['n'] if name in ("single","singleOrNull") else ['n','2','3','4','5']
    array = factory+'('+', '.join(cast(x,item) for x in values)+')'
    if not args:
        if name in ("sum", "average", "first", "firstOrNull", "single", "singleOrNull", "lastOrNull",
                    "count","any","none","isEmpty","isNotEmpty") or re.fullmatch("component[1-5]",name):
            expr = scalar("v",typ.replace('T',item))
        elif name=="toMutableList" or name==f"to{item}Array":
            expr=scalar("v[0]",item)
        else: return
        return f"val v = {array}.{name}(); return {expr}"
    if name in ("indexOf", "contains") and len(args)==1 and args[0] in (item,"T"):
        # These four overloads remain in source but have hiddenSince = 1.7.
        if item in ("Float","Double"): return
        return f"val v = {array}.{name}({cast('3',item)}); return "+scalar("v",typ)
    if not generic and r!="IntArray": return
    return operation(t,array)

def operation(t,src):
    name,args = t["name"],t["params"]
    if name in ("any","all","none","count","indexOfFirst","indexOfLast","first","firstOrNull","last",
                "lastOrNull","find","findLast","filter","filterNot","takeWhile","dropWhile") and len(args)==1 and "->" in args[0]:
        end = "v"
        if name in ("any","all","none"): end="if (v) 1 else 0"
        if name in ("filter","filterNot","takeWhile","dropWhile"): end="v.size"
        if name in ("find","findLast","firstOrNull","lastOrNull"): end="v ?: 0"
        return f"val v = {src}.{name} {{ it >= 3 }}; return {end}"
    if name in ("map","mapIndexed") and len(args)==1:
        op="it + 1" if name=="map" else "i, x -> i + x"
        return f"return {src}.{name} {{ {op} }}.sum()"
    if name in ("fold","foldIndexed","foldRight","foldRightIndexed") and len(args)==2:
        op="i, a, b -> i + a + b" if "Indexed" in name else "a, b -> a + b"
        return f"return {src}.{name}(1) {{ {op} }}"
    if name in ("reduce","reduceOrNull","reduceRight","reduceRightOrNull") and len(args)==1:
        return f"return {src}.{name} {{ a,b -> a + b }}" + (" ?: 0" if name.endswith("Null") else "")
    if name in ("forEach","forEachIndexed") and len(args)==1:
        op="i, x -> result += i + x" if name.endswith("Indexed") else "result += it"
        return f"var result = 0; {src}.{name} {{ {op} }}; return result"
    if name in ("elementAtOrElse","getOrElse") and len(args)==2:
        return f"return {src}.{name}(n) {{ -8 }}"
    if name=="sumOf" and t["result"]=="Int" and len(args)==1:
        return f"return {src}.sumOf {{ x -> x }}"
    if name in ("mapTo","filterTo","filterNotTo") and len(args)==2:
        op="it + 1" if name=="mapTo" else "it > 0"
        return f"val a = ArrayList<Int>(); {src}.{name}(a) {{ {op} }}; return a.sum()"

def caller(file,t):
    r,name,args=t['receiver'],t['name'],t['params']
    leaf=Path(file).name
    if leaf=="_Arrays.kt":return array_test(t)
    if leaf=="_Collections.kt" and r in ("List<T>", "Collection<T>", "Iterable<T>"):
        src="listOf(n, 2, 3, 4, 5)"
        if name in ("component1","component2","first","last") and not args:
            return f"return {src}.{name}()"
        return operation(t,src)
    if leaf=="_Ranges.kt" and name in ("coerceAtLeast","coerceAtMost","coerceIn") and r in ("Byte","Short","Int","Long","Float","Double") and all(a==r for a in args):
        params = ', '.join(cast(x,r) for x in (['-2','5'] if name=="coerceIn" else ['3']))
        return f"val v = {cast('n',r)}.{name}({params}); return "+scalar('v',r)
    if leaf=="bitwiseOperations.kt" and name in ("or","and","xor","inv"):
        param = "" if not args else cast("5",r)
        return f"return {cast('n',r)}.{name}({param}).toInt()"
    if leaf=="FloorDivMod.kt" and r in ("Int","Long") and args==[r]:
        return f"return {cast('n',r)}.{name}({cast('3',r)}).toInt()"
    if leaf=="Numbers.kt" and name in ("rotateLeft","rotateRight") and r in ("Byte","Short"):
        return f"return {cast('n',r)}.{name}(2).toInt()"
    if leaf=="Standard.kt":
        if name=="let": return "return n.let { it + 2 }"
        if name=="with": return "return with(n) { this + 2 }"
        if name=="run": return "return n.run { this + 2 }" if r else "return run { n + 2 }"
        if name=="apply": return "return n.apply { }"
        if name=="also": return "return n.also { }"
        if name in ("takeIf","takeUnless"):return f"return n.{name} {{ it > 0 }} ?: 0"
        if name=="repeat":return "var x=n; repeat(3) { x += it }; return x"
    if leaf=="Strings.kt" and r=="String?" and name=="orEmpty":return 'val s: String? = if (n < 0) null else "ok"; return s.orEmpty().length'
    if leaf=="StringNumberConversions.kt" and r=="String" and not args and name in ("toIntOrNull","toLongOrNull","toShortOrNull","toByteOrNull"):
        return 'val s = if (n > 3) "42" else "-1"; val a=s.'+name+'() ?: return 0; return a.toInt()'
    if leaf=="Preconditions.kt" and name=="check" and args==["Boolean"]:return 'check(n > -10); return n'

def create():
    files={f['path']:f for f in read("inventory") if f['layer']=="commonMain"}
    graph={t['key']:t for t in read("graph")}
    nodes={f["path"]+"#"+str(d["start"]):d for f in files.values()
           for d in f["declarations"] if d["ownerIndex"]==-1}
    baseline={} if SUITE=="consumers" else {t["id"]:t for t in read("consumers/verified")}
    callers={}
    oracle=['@file:Suppress("DEPRECATION", "DEPRECATION_ERROR")', 'import kotlin.experimental.*']
    for item in read("slices/input"):
        path,key=item['path'],item['id']
        f=files[path]
        t=f['declarations'][item['index']]
        if t['kind']!='fun' or t['visibility']!='public' or 'bodyStart' not in t:
            continue
        sample=caller(path,t)
        if not sample:continue
        base=baseline.get(key,{}).get("result")
        if SUITE=="helpers" and base!="raw-kzig":continue
        if SUITE=="relocated" and base!="marker-not-emitted":continue
        raw=(ROOT/path).read_text().encode("utf-16le")
        def cut(a,b):return raw[a*2:b*2].decode('utf-16le')
        common=cut(0,f['declarations'][0]['start'])+cut(t['start'],t['bodyStart'])
        dependencies=[]
        if SUITE=="helpers":
            # Use FIR-resolved top-level functions from the same file only.
            for dest in graph[path+"#"+str(t["start"])]["calls"]:
                node=nodes[dest]
                if dest.split("#")[0]==path and node["kind"]=="fun" and "expect" not in node["flags"]:
                    dependencies.append(node)
            if not dependencies:continue
            common=cut(0,f["declarations"][0]["start"])+"\n".join(cut(n["start"],n["end"]) for n in dependencies)+"\n"+cut(t["start"],t["bodyStart"])
        if SUITE=="relocated":
            common=common.replace("package "+f["pkg"]+"\n","package portable."+f["pkg"]+"\n",1)
        body=cut(t['bodyStart'],t['bodyEnd'])
        tail=cut(t['bodyEnd'],t['end'])
        if body.startswith('{'):
            # A contract, when present, must be the first statement.
            i=1
            if body.lstrip('{ \r\n\t').startswith('contract {'):
                i=body.index('}',body.index('contract {'))+1
            marked=body[:i]+'\n    sdkAuditMarker()\n'+body[i:]
        else:
            marked='run { sdkAuditMarker(); '+body+' }'
        for mode,impl in [("raw",body),("mark",marked)]:
            code=common+impl+tail+'\n'
            if mode=='mark':code+='external fun sdkAuditMarker()\n'
            code+='@kzig.CExport fun auditRun(n: Int): Int { '+sample+' }\n'
            file=OUT/mode/"selected"/key/Path(path).name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(code,encoding="utf-8")
        callers[key]=dict(caller=sample,path=path,line=t['line'],kind=t['kind'],name=t['name'],receiver=t['receiver'],
                          helpers=[n['line'] for n in dependencies])
        oracle.append(f"fun case_{key}(n: Int): Int {{ {sample} }}")
    oracle.append('fun main(){\n    val ns = intArrayOf('+', '.join(map(str,INPUTS))+')')
    oracle.extend('    for (i in ns) println("'+key+' "+case_'+key+'(i))' for key in callers)
    oracle.append('}')
    (OUT/"Oracle.kt").write_text("\n".join(oracle)+"\n")
    (OUT/"callers.json").write_text(json.dumps(callers,indent=1)+"\n")
    print("Consumers:",len(callers),Counter(Path(t["path"]).name for t in callers.values()))
    return callers

def oracle():
    subprocess.run([JAVA, "-Xmx900m", "-cp", CP,"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect",
        "-cp",STDLIB,"-d",OUT/"jvm", OUT/"Oracle.kt"],check=True)
    result = subprocess.check_output([JAVA,"-cp",str(OUT/"jvm")+os.pathsep+str(STDLIB),"OracleKt"],text=True)
    (OUT/"jvm.txt").write_text(result)

def generate(mode):
    subprocess.run([JAVA,"-Xmx1200m","-XX:ActiveProcessorCount=4","-cp",PROBE_CP,"ProbeKt",OUT/mode,
        OUT/(mode+".jsonl"),"selected"],env=dict(os.environ,KZIG_STDLIB_FRIEND="1",KZIG_AUDIT_BATCH="0"),check=True)

def verify():
    jobs=json.loads((OUT/"callers.json").read_text())
    answers={key:[] for key in jobs}
    for line in (OUT/"jvm.txt").read_text().splitlines():
        key,value=line.split()
        answers[key].append(int(value))
    for key,arr in answers.items():
        assert len(arr)==len(INPUTS),key
    reports={mode:{t['file'].split('/')[1]:t for t in read(SUITE+"/"+mode)} for mode in ['raw','mark']}
    c_source="""#include <stdint.h>
#include <stdio.h>
static unsigned calls;
void sdkAuditMarker(void) { ++calls; }
extern int32_t auditRun(int32_t);
#ifdef FAILED
extern uint32_t kzig_last_error(void);
#endif
int main(void) {
    int32_t ns[]={INPUTS};
    for (unsigned i = 0; i < sizeof ns / sizeof ns[0]; ++i) {
        calls=0;
        int32_t value = auditRun(ns[i]);
#ifdef FAILED
        if(kzig_last_error()) return 2;
#endif
        printf("%d %u\\n", value, calls);
    }
    return 0;
}
""".replace("INPUTS",", ".join(map(str, INPUTS)))
    def job(key):
        r=dict(id=key)
        for mode in ['raw','mark']:
            item=reports[mode][key]
            if not item['ok']:
                return dict(r,result=mode+"-kzig",reason=item["diagnostics"][0][:300])
            zig=OUT/(mode+"-outputs")/(item['file']+'.zig')
            if mode=="mark" and "sdkAuditMarker(" not in zig.read_text():
                return dict(r,result="marker-not-emitted")
            with tempfile.TemporaryDirectory(dir=WORK,prefix="invoke-") as tmp:
                folder=Path(tmp)
                (folder/"check.c").write_text(c_source)
                opts=["-DFAILED"] if "export fn kzig_last_error" in zig.read_text() else []
                env=dict(os.environ,ZIG_LOCAL_CACHE_DIR=str(folder/"cache"))
                for phase,cmd in [
                  ("zig",[os.environ["ZIG"],"build-obj",zig,"-O","ReleaseSmall","-j1","-femit-bin=sample.o"]),
                  ("cc",[os.environ.get("CC","cc"),*opts,"-std=c11","-O2","check.c","sample.o","-o","app"]),
                  ("run",["./app"])]:
                    proc=subprocess.run(cmd,cwd=tmp,capture_output=True,text=True,timeout=90,env=env)
                    if proc.returncode:
                        return dict(r,result=mode+"-"+phase,reason=f"{proc.returncode} "+proc.stderr[:210])
                lines=[tuple(map(int,line.split())) for line in proc.stdout.splitlines()]
                assert len(lines)==len(INPUTS)
                if [x for x,_ in lines]!=answers[key]:
                    return dict(r,result=mode+"-different",observed=[x for x,_ in lines],expected=answers[key])
                r[mode]=True
                if mode=="mark" and not all(count==1 for _,count in lines):
                    return dict(r,result="marker-not-called")
        return dict(r,result="verified",inputs=len(INPUTS))
    with (OUT/"verified.jsonl").open("w") as log, concurrent.futures.ThreadPoolExecutor(2) as pool:
        counts=Counter()
        for r in pool.map(job,jobs):
            print(json.dumps(r),file=log,flush=True)
            counts[r['result']]+=1
    print("Compared",counts)

if __name__=="__main__":
    for cmd in sys.argv[1:] or ["create","oracle","raw","mark","verify"]:
        if cmd in ("raw","mark"):generate(cmd)
        else:{"create":create,"oracle":oracle,"verify":verify}[cmd]()
