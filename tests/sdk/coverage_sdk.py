"""Join the SDK inventory to actual call-site links and the pinned upstream audit."""
from collections import Counter
import csv
import io
import json
import zipfile
from run import OUT, ROOT, check


def table(name):
    file=ROOT/"sdk/core/upstream"/name
    with file.open(encoding="utf-8",newline="") as source:
        return list(csv.DictReader(source, delimiter="\t"))


def catalog(archive):
    with zipfile.ZipFile(archive) as z:
        data=z.read("default/resources/kzig/catalog.tsv").decode()
    return list(csv.DictReader(io.StringIO(data),delimiter="\t"))


def identity(r):
    return (r["path"],int(r["line"]),int(r["column"]),r["signature"])


def summarize(output):
    lib=output["library"]
    items=catalog(OUT/"rebuilt.klib")
    seen={identity(row):set() for row in items}
    check(len(seen)==len(items),"duplicate SDK catalog entry")
    for group,value in output.items():
        if not isinstance(value,dict) or "comparisons_per_mode" not in value:
            continue
        indexes=list((OUT/group).glob("*.kzig.json"))
        check(len(indexes)==1, (group, indexes))
        index=json.loads(indexes[0].read_text())
        check(index["coreFingerprint"]==lib["sha256"],group+": SDK changed during verification")
        for r in index["sdkBindings"]:
            location=r["location"]
            start=location["start"]
            key=(location["path"],start["line"],start["column"],r["signature"])
            check(key in seen,(group,"missing catalog entry",key))
            seen[key].add(group)
    origins={(r["sdk_path"],int(r["line"])):r for r in table("origins.tsv")}
    contracts=table("contracts.tsv")
    providers=Counter(t["provider"] for t in contracts)
    counts=Counter()
    touched=Counter()
    rows=[]
    for item in items:
        location=(item["path"],int(item["line"]))
        origin=origins.get(location)
        if item["path"].startswith(("common/","actual/shared/","actual/native/")):
            check(origin is not None,(item,"missing upstream origin"))
        used=seen[identity(item)]
        kind=item["origin"]
        counts[kind]+=1
        if used: touched[kind]+=1
        rows.append(dict(**item,groups=",".join(sorted(used)),source_kind=origin["kind"] if origin else "kzig",
                         upstream=origin["upstream_path"]+":"+origin["upstream_line"] if origin else ""))
    check(len(items)-counts["primitive"]-counts["compiler-class"]==lib["functions"], "wrong number of Kotlin declarations")
    check(counts["primitive"]==lib["primitives"] and counts["compiler-class"]==lib["classes"],"hook/class count differs")
    check(counts["kzig-actual"]==providers["kzig"],"kZig actual inventory mismatch")
    check(counts["upstream-actual"]+counts["compiler-class"]==providers["upstream"]+providers["adapted"],"upstream actual inventory mismatch")
    actuals={(r["path"],r["line"]) for r in items if r["origin"] in ("compiler-class","upstream-actual","kzig-actual")}
    check(actuals=={(c["actual_path"],c["actual_line"]) for c in contracts}, "outdated contract mapping")
    check(len(actuals)==len(contracts), "duplicate Core implementation entry")
    with (OUT/"coverage.tsv").open("w",newline="",encoding="utf-8") as out:
        writer=csv.DictWriter(out,fieldnames=list(rows[0]),delimiter="\t",lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    common=sum(r["layer"]=="commonMain" for r in contracts)
    remaining=sum(r["priority"] in ("P0","P1","P2","宿主") for r in contracts)
    linked=sum(touched.values())-touched["primitive"]-touched["compiler-class"]
    missing = [r["signature"] for r in rows if not r["groups"]]
    check(not missing, f"{len(missing)} unlinked SDK declarations, see coverage.tsv: {missing[:3]}")
    print(f"Core KLIB {linked}/{lib['functions']} distinct Kotlin bindings, {len(contracts)} actuals")
    return dict(inventory=dict(counts), used=dict(touched), linked=linked, actuals=len(contracts),
                providers=dict(providers),common_expect=common,
                target_actuals=remaining,by_priority=dict(Counter(r["priority"] for r in contracts)))
