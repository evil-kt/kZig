"""Package the versioned upstream files and the audit evidence separately."""
from hashlib import sha256
from pathlib import Path
import json, zipfile
from model import ROOT, SRC, WORK, OUT, DOC, COMMIT, digest
from sources import SPARSE
from verify import check

def source_tree(directory, pattern="*"):
    return [p for p in sorted(directory.rglob(pattern)) if p.is_file()
            and not p.is_symlink() and "__pycache__" not in p.parts and ".git" not in p.parts and p.suffix!=".pyc"]

def archive(name, payload):
    path=OUT.parent/(name+".zip")
    def raw(x):
        if isinstance(x,Path):return x.read_bytes()
        if isinstance(x,str):return x.encode("utf-8")
        return x
    checks="".join(sha256(raw(value)).hexdigest()+"  "+k+"\n" for k,value in sorted(payload.items()))
    payload["SHA256SUMS"]=checks
    with zipfile.ZipFile(path,"w",compression=zipfile.ZIP_DEFLATED) as z:
        for k,value in sorted(payload.items()):
            assert not Path(k).is_absolute() and ".." not in Path(k).parts and "\\" not in k
            member=zipfile.ZipInfo(name+"/"+k,(1980,1,1,0,0,0))
            member.external_attr=0o100644<<16
            z.writestr(member,raw(value),compress_type=zipfile.ZIP_DEFLATED)
    with zipfile.ZipFile(path) as z:
        assert z.testzip() is None and len(z.infolist())==len(payload)
        for k,value in payload.items():
            assert z.read(name+"/"+k)==raw(value)
    path.with_suffix(".zip.sha256").write_text(f"{digest(path)}  {path.name}\n")
    print(path,len(payload),"entries",path.stat().st_size,digest(path))

def main():
    hashes=check()
    upstream={"README.md":f"""# Kotlin 2.5.0 · Stdlib 源码快照

JetBrains/kotlin v2.5.0 · {COMMIT}

- commonMain、commonNonJvmMain、webMain、jvmMain 为官方发行源码包解压出的 .kt 文件。
- repo/libraries/stdlib 保留上游目录结构。repo/kotlin-native 包含对应的运行时与 Interop 源码。随附 repo/license 目录。未包含完整 Kotlin 仓库或 Git 历史。
- 顶层附带 Maven Central 的原始 JAR、Gradle 模块元数据及源码集信息。commonMain 的 KotlinVersion.kt 采用发布值 2.5.0，repo 内保留构建前的 2.5.255 占位值。
- 发行物校验值由 kotlin-stdlib-2.5.0.module 给出。使用本包 SHA256SUMS 可对照每一个文件。

[上游源码](https://github.com/JetBrains/kotlin/tree/{COMMIT}/libraries/stdlib) · [授权文本](repo/license/LICENSE.txt) · [NOTICE](repo/license/NOTICE.txt)
"""}
    for item in [*hashes,"kotlin-project-structure-metadata.json"]:upstream[item]=SRC/item
    for directory in ["commonMain","commonNonJvmMain","webMain","jvmMain",*["repo/"+n for n in SPARSE]]:
        for p in source_tree(SRC/directory):
            upstream[p.relative_to(SRC).as_posix()]=p
    archive("kotlin-stdlib-2.5.0-sources",upstream)

    report={
        "README.md":"""# Kotlin 2.5.0 标准库移植审计

先打开 [离线索引](index.html) 或阅读 [完整报告](docs/stdlib-2.5.0.md)。索引可以搜索签名、查看类型成员并导出 CSV。查看上游文件时才需联网。

- docs/stdlib-2.5.0 中的 actual-required.csv 是采用三层共享实现后仍需处理的 542 项。expect-all.csv 收录四层的 754 项。verified.csv 记录 267 个联合调用通过的目标函数。
- tables 中的 common.csv 和 dependencies.csv 可用同一个 ID 关联。files.csv 为整文件结果，consumer-tests.csv 包含未通过的样本和对照试验。
- evidence 中的 jvm.txt 是基准输出。base、prefer、arena 分别为普通降级、源码优先、源码优先且无 GC 的三组联合测试。clean 与 marked 的每一行依次为声明 ID、输入、返回值、标记调用次数与错误码。
- tests/stdlib 包含审计工具。复跑时在配套的 kZig 项目中运行，需已构建 CLI 并准备 Kotlin 上游源码。包里的少量编译器和运行时源文件供对照阅读，独立的 Kotlin 源码快照另行打包。
""",
        "index.html":OUT/"index.html",
        "docs/stdlib-2.5.0.md":ROOT/"docs/stdlib-2.5.0.md",
        "evidence/jvm.txt":WORK/"consumers/jvm.txt",
        "evidence/Oracle.kt":WORK/"consumers/Oracle.kt",
        "evidence/provenance.json":json.dumps(dict(commit=COMMIT,sha256=hashes),indent=2)+"\n",
    }
    for p in source_tree(DOC)+source_tree(ROOT/"tests/stdlib"):
        report[p.relative_to(ROOT).as_posix()]=p
    for k in ["compiler/frontend/src/main/kotlin/org/kzig/frontend/K2Frontend.kt",
              "runtime/stdlib/sequence.zig","runtime/stdlib/string.zig"]:
        report[k]=ROOT/k
    for p in OUT.iterdir():
        if p.suffix in (".json",".csv") and not (DOC/p.name).is_file():
            report["tables/"+p.name]=p
    for name in ["base","prefer","arena"]:
        for mode in ("clean","marked"):
            p=WORK/"combined"/name/mode
            report[f"evidence/{name}/{mode}.txt"]=p/"run.log"
            lines=(p/"compiler.log").read_text().splitlines()
            report[f"evidence/{name}/{mode}-capabilities.txt"]="".join(
                line+"\n" for line in lines if "warning:" not in line
            )
            report[f"evidence/{name}/{mode}-caller.c"]=p/"caller.c"
    for x in report.values():
        text=x.read_bytes() if isinstance(x,Path) else x.encode()
        assert str(Path.home()).encode() not in text and str(WORK).encode() not in text
    archive("kzig-stdlib-2.5.0-audit",report)

if __name__=="__main__":main()
