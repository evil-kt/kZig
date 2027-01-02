#!/usr/bin/env python3
"""Join Core's declaration map to the original 542 target contracts, without a checkout."""
import argparse
from collections import Counter
import csv
import io
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DOC = ROOT / "docs"
ORIGINS = ROOT / "sdk/core/upstream"
DEST = DOC / "sdk-status.csv"
PROVIDERS = {"upstream":"上游 actual", "adapted":"适配上游 actual", "kzig":"kZig actual"}
BUILTINS = {
    "E204":"Any 的装箱、拆箱与相等性由编译器处理。",
    "E404":"Nothing 对应不可返回的控制流。",
    "E469":"Unit 对应无返回值的调用约定。",
    "E232":"实现 Comparable<Self> 的具体类型可参与极值比较，未提供独立擦除接口。",
    "E221":"CharSequence 支持 String 作为底层存储。",
    "E413":"String 使用 UTF-16 码元和 kZig 分配器。",
    "E468":"内建 Throwable 支持消息、可空原因链、身份及可选堆栈。成员清单见 sdk/core/upstream/throwables.tsv。",
    "E246":"内建 AssertionError 继承 Error，编号 19。支持消息、异常原因和 Core 断言。",
    "E249":"NoWhenBranchMatchedException 使用内建异常编号 17。",
    "E250":"内建 UninitializedPropertyAccessException 继承 RuntimeException，编号 20。支持显式构造与捕获。",
    "E727":"OutOfMemoryError 使用内建异常编号 10。",
}
for name in ("E218","E219","E406","E407","E408","E409","E410","E411"):
    BUILTINS[name]="已有标量表示、部分操作与 C ABI，完整成员契约仍需验证。"
for name in ("E205","E207","E208","E209","E210","E211","E212","E213","E214"):
    BUILTINS[name]="已有定长存储、下标、长度与迭代协议，完整类型契约仍需验证。"


def render():
    with (ORIGINS/"contracts.tsv").open(encoding="utf-8", newline="") as f:
        active={r["id"]:r for r in csv.DictReader(f,delimiter="\t")}
    with (DOC/"stdlib-2.5.0/actual-required.csv").open(encoding="utf-8-sig",newline="") as f:
        targets=list(csv.DictReader(f))
    assert len(targets)==542 and len({r["ID"] for r in targets})==542
    sink=io.StringIO(newline="")
    writer=csv.writer(sink,lineterminator="\n")
    writer.writerow(["ID","批次","分组","来源层","包","签名","当前状态","expect 位置","actual 位置","范围或后续工作","上游声明"])
    counts=Counter()
    for target in targets:
        tag=target["ID"]
        implementation=active.pop(tag,None)
        if implementation:
            assert target["签名"] == implementation["signature"],tag
            state=PROVIDERS[implementation["provider"]]
            expect="sdk/core/src/"+implementation["expect_path"]+":"+implementation["expect_line"]
            actual="sdk/core/src/"+implementation["actual_path"]+":"+implementation["actual_line"]
            note="K2 已配对，成员、泛型实例和动态分支的覆盖范围见 SDK 验证。"
        else:
            state="编译器支持子集" if tag in BUILTINS else "未配对"
            expect=actual=""
            note=BUILTINS.get(tag,target["建议"])
        counts[state]+=1
        writer.writerow([tag,target["建议批次"],target["任务组"],target["来源层"],target["包"],target["签名"],
                         state,expect,actual,note,target["声明链接"]])
    assert all(r["priority"]=="上游" for r in active.values())
    return sink.getvalue(),counts


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--check",action="store_true")
    args=parser.parse_args()
    content,counts=render()
    data=content.encode("utf-8-sig")
    if args.check:
        if DEST.read_bytes()!=data:raise SystemExit(f"stale {DEST}, run python3 sdk/tools/status.py")
    else:
        DEST.write_bytes(data)
    print(DEST.name,dict(counts))
