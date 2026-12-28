"""Independent invariants for the published CSVs, combined source bodies and C driver logs."""
from collections import Counter,defaultdict
from pathlib import Path
import csv,json,re
from model import ROOT, SRC, WORK, DOC, OUT, COMMIT, LAYERS, parse, match, digest, optional, fid, key
from sources import prepare

def load(name):
    with (OUT/name).open(encoding="utf-8-sig",newline="") as data:
        return list(csv.DictReader(data))
def check():
    hashes=prepare()
    files,top,members=parse()
    expects,supplied,native,required,steps=match(top)
    summary=json.loads((OUT/"summary.json").read_text())
    assert summary["sourceSets"]==steps
    common,all_expect,actual,verified=map(load,["common.csv","expect-all.csv","actual-required.csv","verified.csv"])
    by_key={t["ID"]:t for t in common}
    assert len(by_key)==len(common)==5252
    assert len(all_expect)==len(expects)==754
    assert len({row["ID"] for row in actual})==len(actual)==len(required)==542
    assert len(verified)==len({t["ID"] for t in verified})==267
    assert len(load("expect-members.csv"))==sum(len(members[fid(e)]) for e in expects.values())
    assert sum(int(a['成员数']) for a in actual)==637
    assert sum(int(t["数量"]) for t in load("groups.csv"))==542
    assert sum(int(t["全部"]) for t in load("packages.csv"))==5252
    assert sum(int(t["原包实测"]) for t in load("packages.csv"))==189
    assert sum(int(t["源码优先实测"]) for t in load("packages.csv"))==267
    assert sum(int(t["Arena 实测"]) for t in load("packages.csv"))==261
    assert sum(t["生成目标文件"]=="True" for t in common)==264
    assert len(load("files.csv"))==217+18
    assert len(load("consumer-tests.csv"))==353+31+82
    scenarios=load("scenarios.csv")
    assert len(scenarios)==717
    assert [sum(r[layer]=="待满足" for r in scenarios) for layer in LAYERS]==[681,637,554,542]
    reference={t["ID"] for t in all_expect}
    assert set(by_key)&reference=={t["ID"] for t in all_expect if t["来源层"]=="commonMain"}
    assert {t["ID"] for t in actual}=={t["ID"] for t in all_expect if t["状态"]=="kZig 待满足"}
    assert all(t["上游对应层"]=="nativeMain" for t in actual)
    for e in all_expect:
        for col in ("声明链接","实现链接"):
            if not e[col]:continue
            path,lineno=e[col].split(COMMIT+"/")[1].rsplit("#L",1)
            source=SRC/"repo"/path
            assert source.is_file() and int(lineno)>0,(source,e["ID"])
    links=load("dependencies.csv")
    assert len(links)==len(common)
    for entry in links:
        for k in ("符号引用","类型引用","直接及间接必需契约"):
            if entry[k]:
                assert set(entry[k].split(","))<=set(by_key)
    for stem in ("common","commonNonJvmMain","src","wasi"):
        assert "compiler_version=2.5.0" in (WORK/("meta-"+stem)/"default/manifest").read_text()
        assert "error:" not in (WORK/("meta-"+stem+".log")).read_text()
    # Independently compare the unmodified Kotlin functions and each runtime observation.
    originals={f"{t['path']}:{t['line']}":t for t in top if t["layer"]=="commonMain"}
    reference_values=defaultdict(list)
    for line in (WORK/"consumers/jvm.txt").read_text().splitlines():
        name,n=line.split()
        reference_values[name].append(int(n))
    assert len(reference_values)==353 and all(len(a)==16 for a in reference_values.values())
    for case,count in [("base",189),("prefer",267),("arena",261)]:
        data=json.loads((OUT/(case+"-merged.json")).read_text())
        folder=WORK/"combined"/case
        keys=set(data['verified_ids'])
        assert count==len(keys)==data["targets"]==data["verified"]
        for id_ in keys:
            pos=by_key[id_]['上游声明']
            t=originals[pos]
            part=(SRC/t["path"]).read_text().encode("utf-16le")[t["start"]*2:t["end"]*2].decode("utf-16le")
            src=(folder/"clean/src"/t["path"]).read_text()
            assert part in src and "package "+t["pkg"]+"\n" in src, (id_,pos)
        for mode,hits in [("clean",0),("marked",1)]:
            observed=defaultdict(list)
            for line in (folder/mode/"run.log").read_text().splitlines():
                name,n,value,marker,error=line.split()
                assert int(marker)==hits and int(error)==0
                observed[name].append(int(value))
            assert set(observed)==keys and all(observed[k]==reference_values[k] for k in keys)
        print("PASS",case,count,"original declarations,",count*16,"JVM comparisons and equal marker observations")
    valid_links={r['ID'] for r in common}
    assert all(row['ID'] in valid_links for row in verified)
    html=(OUT/"index.html").read_text()
    datasets=json.loads(html.split('id="datasets">',1)[1].split("</script>",1)[0])
    assert {k:len(v)-1 for k,v in datasets.items()}==dict(common=5252, actual=754, members=1066,passed=267)
    for name in ("actual-required","expect-all","expect-members","groups","packages","verified","scenarios"):
        assert digest(OUT/(name+".csv"))==digest(DOC/(name+".csv"))
    for p in OUT.iterdir():
        if p.suffix in (".csv",".json",".html"):
            assert not any(s in p.read_text() for s in ("/Users/", "/var/folders/", "/private/tmp/")),(p,"local path")
    print("PASS report, metadata, source locations, scope accounting, 3 joint tests")
    return hashes
if __name__=="__main__":check()
