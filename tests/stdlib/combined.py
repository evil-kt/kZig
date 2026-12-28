"""Recheck a single module, C callers and origin counters, preserving upstream packages."""
from pathlib import Path
from collections import defaultdict
import hashlib, json, os, subprocess, sys, tempfile
from model import SRC, WORK, OUT, read
from consumers import INPUTS, CP, JAVA

def call(where, stage, args, env=None):
    p=subprocess.run(args, cwd=where, env=env, text=True,capture_output=True,timeout=260)
    (where/(stage+".log")).write_text(p.stdout+p.stderr)
    if p.returncode:raise RuntimeError(f"{stage} in {where.name}, exit {p.returncode}: {(p.stdout+p.stderr)[:900]}")
    return p.stdout

def experiment(name, suites, prefer, arena):
    base=WORK/"combined"/name
    base.mkdir(parents=True,exist_ok=True)
    original={f["path"]:f for f in read("inventory") if f['layer']=='commonMain'}
    callers=json.loads((WORK/"consumers/callers.json").read_text())
    helpers=json.loads((WORK/"helpers/callers.json").read_text())
    inputs=defaultdict(dict)
    excluded=[]
    rows={}
    for which in suites:
        for x in read(which+"/verified"):
            if x["result"]!="verified":continue
            k=x['id']
            info=callers[k]
            if arena and info["name"]=="coerceIn":
                excluded.append(k)
                continue
            rows[k]=info
            inputs[info['path']][info['line']]=k
            if which=='helpers':
                for line in helpers[k]['helpers']:inputs[info['path']].setdefault(line,None)
    jvm=defaultdict(list)
    for line in (WORK/"consumers/jvm.txt").read_text().splitlines():
        key,number=line.split()
        jvm[key].append(int(number))
    cbody="""#include "audit.h"
#include <stdint.h>
#include <stdio.h>
static int hits[5000];
void recordSdkHit(int32_t id) { hits[id]++; }
static const int32_t inputs[] = {INPUTS};
static void run(int id, int32_t (*f)(int32_t)) {
  for (size_t i=0;i<sizeof inputs/sizeof inputs[0];++i) {
    hits[id]=0;
    int value=f(inputs[i]);
    printf("d%04d %d %d %d %d\\n",id,inputs[i],value,hits[id],kzig_last_error());
  }
}
int main(void) {
""".replace("INPUTS",", ".join(map(str,INPUTS)))
    cbody+=''.join(f"  run({int(k[1:])}, sdk_{k});\n" for k in sorted(rows))
    cbody+="  return 0;\n}\n"
    results={key:{} for key in rows}
    ran=[]
    for label in ("clean","marked"):
        folder=base/label
        src=folder/"src"
        src.mkdir(parents=True,exist_ok=True)
        if label=="marked":
            (src/"marker.kt").write_text("package auditprobe\n@kzig.NoEscape external fun recordSdkHit(id: Int)\n")
        for path,assign in inputs.items():
            f=original[path]
            raw=(SRC/path).read_text().encode("utf-16le")
            def cut(a,b):return raw[2*a:2*b].decode("utf-16le")
            top=[d for d in f["declarations"] if d['ownerIndex']==-1]
            source=cut(0,top[0]["start"])
            wrappers=[]
            seen=set()
            for d in top:
                if d["line"] not in assign:continue
                k=assign[d["line"]]
                assert d["line"] not in seen and d['kind']=='fun'
                seen.add(d["line"])
                t=cut(d['start'],d['end'])
                if k:
                    assert d['name']==rows[k]['name'] and d["receiver"]==rows[k]['receiver']
                    caller=rows[k]['caller']
                    if arena:
                        wrappers.append(f"private fun invoke_{k}(n: Int): Int {{ {caller} }}\n@kzig.CExport fun sdk_{k}(n: Int): Int = kzig.arena {{ invoke_{k}(n) }}")
                    else:
                        wrappers.append(f"@kzig.CExport fun sdk_{k}(n: Int): Int {{ {caller} }}")
                    if label=="marked":
                        marker=f"auditprobe.recordSdkHit({int(k[1:])})"
                        body=cut(d['bodyStart'],d['bodyEnd'])
                        if body.startswith('{'):
                            j=body.index('}',body.index('contract {'))+1 if body.lstrip('{ \r\n\t').startswith('contract {') else 1
                            body=body[:j]+"\n"+marker+"\n"+body[j:]
                        else:
                            body='run { '+marker+'; '+body+' }'
                        t=cut(d['start'],d['bodyStart'])+body+cut(d['bodyEnd'],d['end'])
                source+='\n'+t+'\n'
            assert seen==assign.keys()
            p=src/path
            p.parent.mkdir(parents=True,exist_ok=True)
            p.write_text(source+'\n'+'\n'.join(wrappers)+'\n')
        cp=os.pathsep.join(([str(WORK/"prefer-source")] if prefer else [])+[str(WORK/"adapter"),CP])
        flags=["--no-gc","--single-threaded"] if arena else ["--gc-stress"]
        call(folder,"compiler",[JAVA,"-Xmx1250m","-XX:ActiveProcessorCount=4","-cp",cp,"org.kzig.cli.MainKt","compile",src,
            *flags,"--dump-capabilities","--emit-header","-o","audit.zig"],dict(os.environ,KZIG_STDLIB_FRIEND="1"))
        (folder/"caller.c").write_text(cbody)
        with tempfile.TemporaryDirectory(dir=WORK,prefix="combined-zig-") as tmp:
            call(folder,"zig",[os.environ["ZIG"],"build-obj","audit.zig","-O","ReleaseSmall","-j2","-femit-bin=audit.o"],
                 dict(os.environ,ZIG_LOCAL_CACHE_DIR=tmp))
        call(folder,"cc",[os.environ.get("CC","cc"),"-std=c11","-Wall","-Wextra","-Werror","caller.c","audit.o","-o","app"])
        output=call(folder,"run",["./app"])
        if arena:assert "local-gc:" not in (folder/"compiler.log").read_text()
        ran.append(output)
        observed=defaultdict(list)
        for line in output.splitlines():
            key,n,ret,hits,code=line.split()
            observed[key].append(tuple(map(int,[n,ret,hits,code])))
        assert observed.keys()==rows.keys()
        for k,values in observed.items():
            assert [v[0] for v in values]==INPUTS
            ok=[v[1] for v in values]==jvm[k] and all(v[3]==0 for v in values)
            if label=="marked":ok=ok and all(v[2]==1 for v in values)
            results[k][label]=ok
        print(name,label,"/".join(map(str,[sum(t[label] for t in results.values()),len(rows)])),"passing",flush=True)
    passed=[k for k,t in results.items() if all(t.values())]
    errors={k:t for k,t in results.items() if not all(t.values())}
    report=dict(files=len(inputs),targets=len(rows),declarations=sum(map(len,inputs.values())),verified=len(passed),
                n=len(INPUTS),verified_inputs=len(passed)*len(INPUTS),original_packages=True,prefer_source=prefer,
                arena=arena,verified_ids=sorted(passed),failed=errors,sha256=[hashlib.sha256(x.encode()).hexdigest() for x in ran])
    (base/"results.json").write_text(json.dumps(report,indent=1)+"\n")
    print("failed",len(errors),list(errors.items())[:3],flush=True)
    if excluded:
        rejected=[]
        for key in excluded:
            folder=base/("check-"+key)
            folder.mkdir(parents=True,exist_ok=True)
            original_file=next((WORK/"consumers/raw/selected"/key).glob("*.kt"))
            code=original_file.read_text().replace("@kzig.CExport fun auditRun","private fun original")
            (folder/"negative.kt").write_text(code+"\n@kzig.CExport fun auditRun(n: Int) = kzig.arena { original(n) }\n")
            p=subprocess.run([JAVA,"-Xmx900m","-XX:ActiveProcessorCount=4","-cp",cp,"org.kzig.cli.MainKt",
                 "compile","negative.kt","--no-gc","--single-threaded","-o","out.zig"],cwd=folder,
                 env=dict(os.environ,KZIG_STDLIB_FRIEND="1"),capture_output=True,text=True,timeout=90)
            assert p.returncode==1 and "exception contains arena storage" in p.stderr,(key,p.stderr)
            rejected.append({"id":key,"reason":p.stderr.strip()})
        (base/"negative.json").write_text(json.dumps(rejected,indent=1)+"\n")
        print("Confirmed per-function Arena diagnostics",len(rejected))

if __name__=="__main__":
    opts={
        "base":(["consumers","helpers"],False,False),
        "prefer":(["consumers","helpers","relocated"],True,False),
        "arena":(["consumers","helpers","relocated"],True,True),
    }
    for name in sys.argv[1:] or opts.keys():experiment(name,*opts[name])
