"""Assert the accounting identity and emit source-linked inventories. No upstream files are modified."""
import csv, json, re, shutil, sys
from collections import Counter, defaultdict
from pathlib import Path
from model import (ROOT, SRC, WORK, DOC, OUT, VERSION, COMMIT, LAYERS, TYPES,
                   parse, match, graph, read, key, fid, optional, signature, where, github, digest)

# These are engineering suggestions for kZig, not Kotlin's module structure.
AREAS={
    "types": ("P0","内建类型与值语义","编译器","落实 Any、基础标量、比较器、装箱与类型信息。核对所有成员，保留值复制和身份区别。"),
    "array": ("P0","数组类型与构造","编译器 + 内存","提供 Array、基本数组、变参和空数组入口。分配继承当前 MemoryScope。"),
    "enum": ("P1","枚举","编译器","使用枚举元数据生成查找与 entries。核对类型和错误处理。"),
    "exc": ("P0","异常与断言","编译器 + Runtime","接入异常身份、消息、suppressed 和栈信息。关闭异常的目标需显式检查。"),
    "arrayOps": ("P1","数组与集合操作","Kotlin + 内存","优先复用 Native 生成的重载模板。将复制、排序、初始化与边界检查接到 kZig 的布局和分配器。"),
    "storage": ("P0","共享集合内部存储","编译器 + 内存","补齐未初始化数组、清除槽位、替换与复制。引用存储需要保持扫描与跨堆约束。"),
    "compare": ("P1","比较与极值","Kotlin + 标量","按重载族实现 minOf 和 maxOf，检查 NaN、正负零及无符号语义。"),
    "math": ("P1","数学函数","Kotlin + 数学后端","纯 Kotlin 包装优先复用。外部数学函数映射到 Zig 或独立数学实现，并做精度和边界差分。"),
    "numbers": ("P0","数值转换与位操作","Kotlin + 标量","复用算法，核对原始位模式、NaN 归一化、移位、无符号转换及溢出。"),
    "textBase": ("P0","字符串与字符基础","编译器 + 内存","定义 String、CharSequence、UTF-16 索引、复制与构造，在 kZig 运行时实现存储。"),
    "text": ("P1","文本与编码","Kotlin + 文本后端","保留 Kotlin 包装，适配 UTF-8、大小写、搜索、比较、数值解析与格式化。"),
    "unicode": ("P1","字符与 Unicode 原语","Kotlin + 数据表","复用上游 Unicode 数据和算法，补齐代码点、代理对和大小写操作。"),
    "regex": ("P2","正则与规范化","文本后端","提供规范分解和组合类数据，核对 Regex 使用的辅助对象。"),
    "dtoa": ("P1","浮点格式化底层数组","编译器 + 内存","替换 dtoa 内部的 unchecked 读写和复制。限定可用范围并检查边界假设。"),
    "atomics": ("P2","原子操作","Runtime + 后端","接原子数组与引用更新。区分标量操作和包含托管引用的安全发布。"),
    "lazy": ("P2","延迟初始化与单次消费","Kotlin + 同步","实现 lazy 的线程安全策略与 ConstrainedOnceSequence 的一次性语义。"),
    "reflect": ("P2","反射与关联对象","编译器 + RTTI","先明确最小类型元数据。完整反射与关联对象可以独立作为可选功能。"),
    "coroutine": ("P2","协程","编译器 + Runtime","需要 continuation、挂起点、恢复与取消语义。局部任务原型不能完整覆盖。"),
    "time": ("P1","时间数值与序列化","Kotlin + 适配","复用单位换算，替换格式化及序列化协议。"),
    "clock": ("宿主","系统时间与单调时钟","平台服务","按目标接入实时时钟或单调时钟，明确时钟精度与缺失能力。"),
    "io": ("宿主","控制台","平台服务","由宿主提供输入输出。无控制台目标按需禁用相应 API。"),
    "random": ("宿主","默认随机源与 UUID","平台服务","由目标提供默认随机源或注入实现。UUID 所需的随机源单列契约。"),
    "randomMath": ("P1","随机数纯计算","Kotlin + 标量","doubleFromParts 由整数组合生成浮点结果，可单独移植。"),
    "annotations": ("P2","平台标记与兼容接口","类型适配","审查序列化标记、对象预建注解与 KonanSet，按 kZig 语义替换。"),
    "bitset": ("P2","BitSet 辅助结构","Kotlin + 内存","检查正则依赖，可采用兼容位图实现。"),
}

def area(t):
    p,n=t["pkg"],t["name"]
    path=Path(t["path"]).name
    if p=="kotlin":
        if n in ("Throwable","assert","OutOfMemoryError") or path=="ExceptionsH.kt":
            return "io" if n=="printStackTrace" else "exc"
        if n in ("String","CharSequence","toString","plus"): return "textBase"
        if n in ("enumValues","enumValueOf","Enum"): return "enum"
        if n=="lazy":return "lazy"
        if path in ("UnsignedCommon.kt","KotlinH.kt","Numbers.kt"): return "numbers"
        if path in ("Library.kt","Arrays.kt","Array.kt","ArrayIntrinsics.kt"): return "array"
        return "types"
    if p=="kotlin.collections":
        return "storage" if t["layer"]=="nativeWasmMain" else "arrayOps"
    if p=="kotlin.text":
        if n in ("isHighSurrogate","isLowSurrogate","isISOControl","isSupplementaryCodePoint",
                 "isSurrogatePair","toChars","toCodePoint"):return "unicode"
        if n in ("String","concatToString","toCharArray","substring","unsafeStringFromCharArray",
                 "insertString","insertInt"):return "textBase"
        return "text"
    if p=="kotlin.io":return "annotations" if n=="Serializable" else "io"
    if p=="kotlin.time":
        return "clock" if n in ("MonotonicTimeSource","systemClockNow","ValueTimeMarkReading") else "time"
    if p=="kotlin.random":return "randomMath" if n=="doubleFromParts" else "random"
    return {"kotlin.math":"math","kotlin.comparisons":"compare","kotlin.concurrent.atomics":"atomics",
        "kotlin.reflect":"reflect","kotlin.internal.dtoa":"dtoa","kotlin.native.internal":"annotations",
        "kotlin.native":"bitset","kotlin.enums":"enum","kotlin.uuid":"random","kotlin.sequences":"lazy",
        "kotlin.coroutines":"coroutine","kotlin.coroutines.intrinsics":"coroutine","kotlin.text.regex":"regex"}[p]

def table(name, rows, dest=OUT):
    if not rows: raise ValueError(name)
    with (dest/f"{name}.csv").open("w",encoding="utf-8-sig",newline="") as stream:
        writer=csv.DictWriter(stream,fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)

def clean(msg):
    msg=re.sub(r"(?:(?:/private)?/var/folders|/tmp)/.*?/kzig-src-[^/]+/\d+/", "",msg)
    return msg.replace(str(WORK)+"/","").replace(str(ROOT)+"/","").splitlines()[0][:240] if msg else ""

def diagnostic(r):
    return clean(r.get('diagnostics',[""])[0]) if r.get('diagnostics') else ''

def probe_status(r):
    if r["ok"]:return "生成 Zig"
    reason=diagnostic(r)
    if 'no supported top-level functions' in reason:return "无独立入口"
    for stage in ("K2","FIR","IR","DRIVER","INPUT","CODEGEN"):
        if f'[{stage}]' in reason:return stage+" 未通过"
    raise ValueError(r)

def ref_kind(t):
    if t['kind'] in TYPES:return "类型或别名"
    if 'external' in t['flags']:return "external"
    assert t['hasBody']
    return "Kotlin 函数体或访问器"

def roles(t):
    if optional(t):return "可选注解"
    if "expect" in t["flags"]:return "必需 expect"
    if t["hasBody"]:return "已有函数体或访问器"
    return "已有类型或别名"

def run():
    for path in (OUT,DOC):path.mkdir(exist_ok=True,parents=True)
    files,top,members=parse()
    expects,supplied,native,required,balance=match(top)
    nodes,edges,direct,transitive,calls,type_uses,metrics=graph(top)
    common=list(nodes.values())
    identifiers={k:f"E{i:03d}" for i,k in enumerate(expects,1)}
    ids={fid(t):identifiers[k] for k,t in expects.items()}
    slices=read('slices/input')
    for t in slices:ids[t["path"]+"@"+str(t["index"])]=t["id"]
    for k,t in nodes.items():
        if k not in ids:ids[k]=ids[t["path"]+"@"+str(t["index"])]
    assert len(set(ids[k] for k in nodes))==len(nodes)==5252
    assert len(required)==542 and len(expects)==754
    def links(keys):return ",".join(sorted(ids[k] for k in keys))
    def members_of(t):return members[fid(t)]
    expectations=[]
    member_rows=[]
    for k,e in expects.items():
        impl=supplied.get(k) or native.get(k)
        public_role="可选注解" if optional(e) else "kZig 待满足" if k in required else "上游共享实现"
        local_members=members_of(e)
        actual_members=members_of(impl) if impl else []
        ext=sum('external' in m['flags'] for m in actual_members)
        if k in required:
            priority,group,method,note=AREAS[area(e)]
        elif optional(e):
            priority,group,method,note="可省略","可选注解","按目标选择","OptionalExpectation 允许没有 actual。若选择实现，需明确对应平台语义。"
        else:
            priority,group,method,note="上游","共享层","复用候选","上游已提供 actual，需满足它的依赖和 kZig 的类型、生命周期约束。"
        expectations.append({
            "ID":identifiers[k],"状态":public_role,"建议批次":priority,"任务组":group,"建议落点":method,
            "来源层":e['layer'],"包":e['pkg'],"可见性":e["visibility"],"类型":e["kind"],"签名":signature(e),
            "成员数":len(local_members),"公共实现直接引用数":calls[fid(e)] if e['layer']=="commonMain" else "",
            "含类型引用数":type_uses[fid(e)] if e['layer']=="commonMain" else "",
            "声明位置":where(e),"上游对应层":impl["layer"] if impl else "无",
            "参考形式":ref_kind(impl) if impl else "无","参考类型":impl["kind"] if impl else "",
            "参考类型内external":ext,"参考实现位置":where(impl) if impl else "",
            "标签":", ".join(e["annotations"]),"参考注解":", ".join(impl["annotations"]) if impl else "",
            "建议":note,"声明链接":github(e),"实现链接":github(impl) if impl else ""})
        for m in local_members:
            member_rows.append({"所属ID":identifiers[k],"状态":public_role,"来源层":e["layer"],"包":e['pkg'],
                "所属类型":e["name"],"可见性":m["visibility"],"类别":m["kind"],"签名":signature(m),
                "位置":where(m),"链接":github(m)})
    pending=sorted([t for t in expectations if t["状态"]=="kZig 待满足"],
                   key=lambda t:(t["建议批次"],t["任务组"],t["包"],-int(t["公共实现直接引用数"] or 0),t["签名"]))
    table("actual-required",pending)
    table("expect-all",expectations)
    table("expect-members",member_rows)
    table("layers",balance)
    table("actual-required",pending,DOC)
    table("expect-all",expectations,DOC)
    table("expect-members",member_rows,DOC)
    areas=[]
    for id_,(priority,group,method,note) in AREAS.items():
        matches=[r for r in pending if r['任务组']==group]
        if not matches:continue
        areas.append(dict(批次=priority,任务组=group,数量=len(matches),公开=sum(t['可见性']=='public' for t in matches),
            成员=sum(t['成员数'] for t in matches),参考外部函数=sum(t['参考形式']=='external' for t in matches),
            参考成员外部=sum(t['参考类型内external'] for t in matches),建议落点=method,建议=note))
    assert sum(a["数量"] for a in areas)==len(pending)
    table("groups",areas)
    table("groups",areas,DOC)

    # A contract can be supplied in a later layer, which can add requirements of its own.
    scenarios=[]
    for t in expectations:
        if t["状态"]=="可选注解":continue
        birth=LAYERS.index(t["来源层"])
        provided=LAYERS.index(t["上游对应层"]) if t["上游对应层"] in LAYERS else len(LAYERS)
        scenarios.append({"ID":t["ID"],"包":t["包"],"签名":t["签名"],
            **{layer:("未引入" if n<birth else "待满足" if n<provided else "已有共享实现")
               for n,layer in enumerate(LAYERS)},
            "参考层":t["上游对应层"],"参考实现":t["实现链接"]})
    for step in balance:
        assert sum(s[step["layer"]]=="待满足" for s in scenarios)==step["remaining"]
    table("scenarios",scenarios)
    table("scenarios",scenarios,DOC)

    probes={mode:{r["file"]:r for r in read(mode)} for mode in ["raw","allowed","friend"]}
    slice_results={item["file"].split('/')[1]:item for p in sorted((WORK/"slices").glob('part-*.jsonl'))
                   for item in map(json.loads,p.open())}
    objects={item["id"]:item for item in read('slices-objects')}
    whole={item["id"]:item for item in read("whole-objects")}
    assert len(slice_results)==4535
    assert {k for k,v in slice_results.items() if v["ok"]}==set(objects)
    assert {k for k,v in probes['friend'].items() if v["ok"]}==set(whole)
    suite_names=["consumers","helpers","relocated"]
    verified={s:{item["id"]:item for item in read(s+"/verified")} for s in suite_names}
    callers={s:json.loads((WORK/s/"callers.json").read_text()) for s in suite_names}
    for s in suite_names:
        assert len(callers[s])==len(verified[s]) and callers[s].keys()==verified[s].keys()
    assert set(verified['helpers']).isdisjoint(verified['relocated'])
    assert set(verified['helpers'])|set(verified['relocated']) <= set(verified['consumers'])
    for k in verified["helpers"]:assert verified["consumers"][k]["result"]=="raw-kzig"
    for k in verified["relocated"]:assert verified["consumers"][k]["result"]=="marker-not-emitted"
    labels={"consumers":"原包单声明","helpers":"原包带同文件依赖","relocated":"仅改包名"}
    checked={k:labels[s] for s,d in verified.items() for k,t in d.items() if t["result"]=="verified"}
    original={k for k in checked if checked[k]!=labels['relocated']}
    merged={}
    control={}
    for case in ("base","prefer","arena"):
        p=WORK/"combined"/case
        info=json.loads((p/"results.json").read_text())
        assert not info["failed"] and info["targets"]==info["verified"]==len(set(info["verified_ids"]))
        for variant,sha in zip(("clean","marked"),info["sha256"]):
            assert digest(p/variant/"run.log")==sha
        merged[case]=set(info["verified_ids"])
        control[case]={k:v for k,v in info.items() if k not in ("verified_ids","failed")}
        shutil.copyfile(p/"results.json",OUT/(case+"-merged.json"))
    rejected=json.loads((WORK/"combined/arena/negative.json").read_text())
    assert merged["base"]==original and merged["prefer"]==set(checked)
    assert merged["prefer"]-merged["arena"]=={r["id"] for r in rejected}
    assert all(callers["consumers"][r["id"]]["name"]=="coerceIn" for r in rejected)
    shutil.copyfile(WORK/"combined/arena/negative.json",OUT/"arena-negative.json")
    probe_summary={}
    for layer in ("commonMain","commonNonJvmMain"):
        probe_summary[layer]={}
        for mode,table0 in probes.items():
            selected=[r for name,r in table0.items() if name.startswith(layer+"/")]
            probe_summary[layer][mode]=dict(stages=Counter(probe_status(t) for t in selected),
                package=sum(t["packageRejected"] for t in selected), multiplatform=sum(t["kmpRejected"] for t in selected),
                access=sum(t["accessRejected"] for t in selected))
    file_rows=[]
    for f in files:
        if f['layer'] not in ["commonMain","commonNonJvmMain"]:continue
        name=f["path"]
        roots=[t for t in f["declarations"] if t["ownerIndex"]==-1]
        req=[t for t in roots if "expect" in t["flags"]]
        file_rows.append({"文件":name,"包":f["pkg"],"顶层声明":len(roots),"expect":len(req),
            "可选注解":sum(optional(t) for t in req),"有实现的顶层函数或属性":sum(t["hasBody"] and t not in req for t in roots),
            "文件构成":"纯契约" if len(req)==len(roots) else "混合" if req else "无 expect",
            "原版":probe_status(probes['raw'][name]),"原版首条":diagnostic(probes['raw'][name]),
            "只开包名":probe_status(probes['allowed'][name]),"实验配置":probe_status(probes['friend'][name]),
            "实验首条":diagnostic(probes['friend'][name]),
            "Zig 函数":whole.get(name,{}).get("functions",""),"Zig 类型":whole.get(name,{}).get("types",""),
            "Zig 目标文件":str(whole[name]["ok"]) if name in whole else ""})
    table("files",file_rows)
    catalog=[]
    detail=[]
    bypackage=defaultdict(Counter)
    for i,t in nodes.items():
        rowid=ids[i]
        role=roles(t)
        x=slice_results.get(rowid)
        obj=objects.get(rowid)
        if x:
            assert t["path"].split("/")[-1]==x["file"].split("/")[-1]
        b=verified['consumers'].get(rowid)
        follow=verified['helpers'].get(rowid) or verified['relocated'].get(rowid)
        rank=checked.get(rowid)
        labels0=bypackage[t['pkg']]
        labels0.update(["全部",role])
        if "expect" not in t['flags']:labels0.update(["非 expect"])
        elif key(t) in required:labels0.update(["至目标层"])
        elif not optional(t):labels0.update(["共享层匹配"])
        if obj and obj["ok"]:labels0.update(["独立目标文件"])
        if rowid in original:labels0.update(["原包实测"])
        if rowid in merged["prefer"]:labels0.update(["源码优先实测"])
        if rowid in merged["arena"]:labels0.update(["Arena 实测"])
        confirmed={"普通分派联合":rowid in original,"源码优先联合":rowid in merged["prefer"],
                   "Arena 联合":rowid in merged["arena"]}
        entry={"ID":rowid,"包":t["pkg"],"签名":signature(t),"类型":t["kind"],"可见性":t["visibility"],
            "源码分类":role,"修饰符":" ".join(t["flags"]),"注解":", ".join(t["annotations"]),
            "generated":t["path"].startswith("commonMain/generated/"),
            "独立编译":probe_status(x) if x else "","首条诊断":diagnostic(x) if x else "",
            "生成目标文件":str(obj["ok"]) if obj else "","独立函数数":obj["functions"] if obj else "",
            "原包单项调用":b["result"] if b else "","带依赖或改包调用":follow["result"] if follow else "",
            "首次单项验证":rank or "",**confirmed,"直接引用契约数":len(direct[i]),"间接及直接引用契约数":len(transitive[i]) if i not in transitive[i] else "",
            "直接引用契约ID":links(direct[i]),"上游声明":where(t),"链接":github(t)}
        catalog.append(entry)
        if not b:continue
        for s,tests in verified.items():
            if rowid not in tests:continue
            p=tests[rowid]
            detail.append({"ID":rowid,"实验":labels[s],"包":t["pkg"],"签名":signature(t),
                "结果":p["result"],"比较结果一致":bool(p.get("raw")),"确认执行次数":p.get("inputs",0),**confirmed,
                "调用":callers[s][rowid]["caller"],"同文件依赖行号":", ".join(map(str,callers[s][rowid]["helpers"])),
                "诊断":clean(p.get("reason","")),"上游位置":where(t),"链接":github(t)})
    table("common",catalog)
    table("consumer-tests",detail)
    confirm=[r for r in detail if r["结果"]=="verified"]
    assert len(confirm)==len(checked)
    table("verified",confirm)
    table("verified",confirm,DOC)
    packages=[{"包":pkg,**{k:c[k] for k in ["全部","非 expect","已有函数体或访问器","已有类型或别名","必需 expect","可选注解","共享层匹配","至目标层","独立目标文件","原包实测","源码优先实测","Arena 实测"]}} for pkg,c in sorted(bypackage.items())]
    table("packages",packages)
    table("packages",packages,DOC)
    table("dependencies",[{"ID":ids[k],"符号引用":links(set(d["calls"])),"类型引用":links(set(d["types"])),
        "直接及间接必需契约":links(transitive[k]) if k not in transitive[k] else "",
        "未映射的合成或调用符号":" | ".join(d["unmatched"])} for k,d in edges.items()])
    counts_by_layer={l:Counter(roles(t) for t in top if t['layer']==l and "expect" in t["flags"]) for l in LAYERS}
    summary={
      "version":VERSION, "commit":COMMIT, "sourceSets":balance, "contractKinds":counts_by_layer,
      "common":{"declarations":len(nodes),"roles":Counter(roles(t) for t in common),
                "noExpectKinds":Counter(t["kind"] for t in common if "expect" not in t["flags"]),
                "expectKinds":Counter(t["kind"] for t in common if "expect" in t["flags"] and not optional(t)),
                "noExpectVisibility":Counter(t["visibility"] for t in common if "expect" not in t["flags"]),
                "requiredVisibility":Counter(t["visibility"] for t in common if "expect" in t["flags"] and not optional(t)),
                "fileMix":Counter(r['文件构成'] for r in file_rows if r["文件"].startswith('commonMain/')),
                "sourceRoots":Counter(t["repoPath"].split("/")[2] for t in common),
                "requiredMembers":sum(len(members[fid(t)]) for t in common if "expect" in t["flags"] and not optional(t))},
      "leaf":{"total":len(pending),"visibility":Counter(t["visibility"] for t in required.values()),
          "reference":Counter(ref_kind(native[k]) for k in required),
          "kind":Counter(t["kind"] for t in required.values()),
          "referenceGenerated":sum("/generated/" in native[k]["path"] for k in required),
          "externalAnnotations":Counter(x for k in required if 'external' in native[k]['flags'] for x in native[k]['annotations'] if x in ['TypedIntrinsic','GCUnsafeCall']),
          "externalMembers":sum(r["参考类型内external"] for r in pending),
          "memberCount":sum(r["成员数"] for r in pending),
          "origin":Counter(t["layer"] for t in required.values()),
          "packages":Counter(t["pkg"] for t in required.values()),
          "priorities":Counter(r['建议批次'] for r in pending)},
      "fir":metrics, "fileProbes":probe_summary,"wholeObjects":whole,"merged":control,
      "sliceStages":Counter(probe_status(x) for x in slice_results.values()),
      "slicesOk":Counter(t["类型"] for t in catalog if t["生成目标文件"]=="True"),
      "tests":{s:Counter(t["result"] for t in d.values()) for s,d in verified.items()},
      "verified":Counter(checked.values()), "directInputs":sum(r["确认执行次数"] for r in confirm if r["ID"] in original),
      "directVerified":len(original),"totalVerified":len(checked),
      "directAlsoObject":len(original&objects.keys()),
      "directTemplates":sum(r["ID"] in original and r["独立编译"]=="无独立入口" for r in catalog),
    }
    (OUT/"summary.json").write_text(json.dumps(summary,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    assert sum(p['非 expect'] for p in packages)==len(slice_results)
    assert sum(p['全部'] for p in packages)==len(nodes)
    print(json.dumps(summary["tests"],ensure_ascii=False))
    return summary,expectations,pending,areas,packages,catalog,confirm,detail

if __name__=="__main__":run()
