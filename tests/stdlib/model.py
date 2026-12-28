"""Declaration inventory, reference matching and FIR graph for Kotlin stdlib 2.5.0."""
from pathlib import Path
from collections import Counter, defaultdict
import os, re, json, hashlib, zipfile
VERSION = "2.5.0"
COMMIT = "9e595e8c8769c928d75875e38cf9daa27f10105e"
ROOT = Path(__file__).resolve().parents[2]
SRC = Path(os.environ.get("SDK_INPUT", ROOT / ".kzig/upstream/kotlin-stdlib-2.5.0"))
WORK = Path(os.environ.get("SDK_WORK", ROOT / "build/stdlib-audit"))
OUT = ROOT / "build/reports/stdlib-2.5.0"
DOC = ROOT / "docs/stdlib-2.5.0"
LAYERS = ("commonMain","commonNonJvmMain","nativeWasmMain","nativeWasmWasiMain")
TYPES = {"class","annotation","enum","interface","object","typealias"}
def read(name):
    return [json.loads(line) for line in (WORK / (name+".jsonl")).open(encoding="utf-8")]
def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def verify_sources():
    """Use published bytes (including the release build's version substitution)."""
    import subprocess
    repo = SRC/"repo"
    assert subprocess.check_output(["git","rev-parse","HEAD"],cwd=repo,text=True).strip()==COMMIT
    roots = ["common/src","src","unsigned/src","common-non-jvm/src","common-js-wasmjs/src"]
    by_content={}
    for name in roots:
        for path in (repo/"libraries/stdlib"/name).rglob("*.kt"):
            raw=path.read_bytes()
            if path.name=="KotlinVersion.kt":
                raw=raw.replace(b"KotlinVersion(2, 5, 255)",b"KotlinVersion(2, 5, 0)")
            assert raw not in by_content
            by_content[raw]=path.relative_to(repo).as_posix()
    original={}
    for layer in ("commonMain","commonNonJvmMain","webMain"):
        for path in (SRC/layer).rglob("*.kt"):
            original[path.relative_to(SRC).as_posix()]=by_content.pop(path.read_bytes())
    assert not by_content
    return original

def key(t):
    """PSI-based key, include receiver, overload, parameter types, varargs and type parameter arity."""
    def norm(type_):
        for i,name in enumerate(t['typeNames']):
            type_=re.sub(r'\b'+re.escape(name)+r'\b','κ'+str(i),type_)
        type_=re.sub(r'\b(kotlin\.)+([a-z]+\.)*','',type_)
        return re.sub(r'\s+','',type_)
    k="class" if t["kind"] in TYPES else 'val' if t["kind"]=='var' else t["kind"]
    core=(t["pkg"],k,t["name"])
    if k=="class": return core
    return core+(norm(t['receiver']),tuple(norm(x) for x in t['params']),tuple(t['vararg']),len(t['typeNames']))

def signature(t):
    typ=t["kind"]
    who=(t['parent']+"." if t['parent'] else "")
    if typ in TYPES or typ=="enum entry": return typ+" "+who+t["name"]+t['generic']
    receiver=t["receiver"]+"." if t["receiver"] else ""
    gen=t['generic']+" " if t['generic'] else ""
    params=', '.join(("vararg " if var else "")+s for s,var in zip(t["params"],t["vararg"]))
    args=f"({params})" if typ in ("fun","constructor") else ""
    ret=": "+t["result"] if t["result"] else ""
    return typ+" "+gen+who+receiver+t['name']+args+ret

def where(t):
    return f"{t['path']}:{t['line']}"
def github(t):
    return f"https://github.com/JetBrains/kotlin/blob/{COMMIT}/{t['repoPath']}#L{t['line']}"
def optional(t):
    return 'OptionalExpectation' in t["annotations"]
def fid(t):
    return t['path']+'#'+str(t['start'])

def parse():
    files=read("inventory")
    original=verify_sources()
    raw, top, members=[],[],defaultdict(list)
    for f in files:
        assert not f["errors"], (f["path"],f["errors"])
        owners={}
        for d in f['declarations']:
            t={**{k:f[k] for k in ("layer","path","pkg")},**d}
            t["repoPath"]=original.get(t['path'],t['path'].removeprefix("repo/"))
            raw.append(t)
            if t["ownerIndex"]==-1:
                top.append(t)
                owners[t["index"]]=t
            else:
                owner=owners[t["ownerIndex"]]
                owners[t["index"]]=owner
                members[fid(owner)].append(t)
    meta=read("metadata")
    for layer in ("commonMain","commonNonJvmMain","webMain"):
        def kind(t):
            if t['kind'] in TYPES-{'typealias'}:return 'class'
            return "property" if t['kind'] in {"val","var"} else t["kind"]
        source_keys=Counter((t['pkg'],t['name'],kind(t),'expect' in t['flags']) for t in top if t['layer']==layer)
        binary_keys=Counter((t['pkg'],t['name'],t['kind'],t['expect']) for t in meta if t['layer']==layer)
        assert source_keys==binary_keys,(source_keys-binary_keys,binary_keys-source_keys)
    return files,top,members

def match(top):
    """Apply source sets in dependency order. Typealiases may fulfill an expected type."""
    expects, supplied, native, balance={}, {}, {}, []
    for layer in (*LAYERS,"nativeMain"):
        origins=[t for t in top if t['layer']==layer]
        exp=[t for t in origins if 'expect' in t['flags']]
        actuals=[t for t in origins if 'actual' in t['flags']]
        added=provided=0
        for t in exp:
            k=key(t)
            assert k not in expects,k
            expects[k]=t
            added+=not optional(t)
        for t in actuals:
            if t['pkg']=="kotlin.test":
                assert layer=="nativeMain"
                continue
            k=key(t)
            assert k in expects and k not in supplied and k not in native, (k,where(t))
            e=expects[k]
            assert e['layer']!=layer
            if t['kind'] not in TYPES:
                # Two Unit-returning StringBuilder functions omit the type in common.
                assert (e["result"] or "Unit")== (t["result"] or "Unit"),(k,e["result"],t["result"])
            if layer=="nativeMain":
                native[k]=t
            else:
                supplied[k]=t
                provided+=not optional(e)
        if layer!="nativeMain":
            balance.append({"layer":layer, "files":len({t["path"] for t in origins}), "declarations":len(origins),
                            "added":added, "newOptional":len(exp)-added, "filled":provided,
                            "optionalFilled":len(actuals)-provided,
                            "remaining":sum(not optional(e) and k not in supplied for k,e in expects.items())})
    required={k:t for k,t in expects.items() if k not in supplied and not optional(t)}
    assert set(required)<=set(native)
    return expects,supplied,native,required,balance

def graph(top):
    nodes={fid(t):t for t in top if t["layer"]=="commonMain"}
    data={r["key"]:r for r in read("graph")}
    assert set(nodes)==set(data)
    deps={i:set(row["calls"]) for i,row in data.items()}
    both={i:deps[i]|set(row["types"]) for i,row in data.items()}
    required={i for i,t in nodes.items() if "expect" in t["flags"] and not optional(t)}
    bodies={i for i,t in nodes.items() if "expect" not in t["flags"] and t['hasBody']}
    def closure(edges):
        found={i:({i} if i in required else set()) for i in nodes}
        changed=True
        while changed:
            changed=False
            for i,local in edges.items():
                if i in required:continue
                v=set().union(*(found[j] for j in local))
                if not v<=found[i]:
                    found[i]|=v
                    changed=True
        return found
    reachable=closure(deps)
    types_reachable=closure(both)
    def freq(d):return Counter(v for i in bodies for v in (d[i]&required))
    freq_calls=freq(deps)
    freq_both=freq(both)
    direct={i:deps[i]&required for i in nodes}
    metrics={"bodies":len(bodies),"generated":sum(nodes[i]['path'].startswith('commonMain/generated/') for i in bodies),
             "direct":sum(bool(direct[i]) for i in bodies),"transitive":sum(bool(reachable[i]) for i in bodies),
             "withTypesDirect":sum(bool(both[i]&required) for i in bodies),
             "withTypesTransitive":sum(bool(types_reachable[i]) for i in bodies),
             "notMapped":Counter(s for t in data.values() for s in t["unmatched"])}
    return nodes, data, direct, reachable, freq_calls, freq_both, metrics

if __name__=="__main__":
    files,top,members=parse()
    exp,sup,nat,req,rows=match(top)
    print(rows)
    print(graph(top)[-1])
