#!/usr/bin/env python3
"""Rebuild pinned Kotlin source slices. Ordinary kZig builds use the checked-in result."""
import argparse
import csv
import json
import os
import re
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / "tests/stdlib"))
from model import COMMIT, SRC, parse, key, signature, github

CORE = ROOT / "sdk/core"
NUMBERS = {"Byte", "Short", "Int", "Long", "Float", "Double"}
ARRAYS = {name+"Array" for name in NUMBERS | {"Char", "Boolean"}}

ARRAY_ALGORITHMS = set("""
    all any none count first firstOrNull last lastOrNull single singleOrNull find findLast
    indexOfFirst indexOfLast lastIndex elementAtOrElse elementAtOrNull getOrElse getOrNull
    dropWhile filter filterNot filterTo filterNotTo filterIndexed filterIndexedTo
    map mapTo mapIndexed mapIndexedTo fold foldIndexed foldRight foldRightIndexed
    forEach forEachIndexed onEach onEachIndexed reduce reduceIndexed reduceIndexedOrNull
    reduceOrNull reduceRight reduceRightIndexed reduceRightIndexedOrNull reduceRightOrNull
""".split())

CHARACTER = set("""
    isUpperCase isLowerCase isDigit isLetter isLetterOrDigit isWhitespace
    uppercaseChar lowercaseChar
""".split())
CHAR_BRIDGES = {"isHighSurrogate", "isLowSurrogate", "isISOControl"}
STRING_NUMBERS = {"toByte","toShort","toInt","toLong"}
NATIVE_STRINGS = {"String","toCharArray","concatToString","substring","startsWith","endsWith","equals","compareTo","toBoolean","contentEquals"}
TEXT_SEARCH = {"nativeIndexOf","nativeLastIndexOf","repeat","replace","replaceFirst"}
TABLES = {"_DigitChars.kt","_LetterChars.kt","_OtherLowercaseChars.kt","_OtherUppercaseChars.kt",
          "_WhitespaceChars.kt","_UppercaseMappings.kt","_LowercaseMappings.kt"}

COLLECTION_ALGORITHMS = ARRAY_ALGORITHMS | set("""
    average sum component1 component2 component3 component4 component5
    takeWhile dropWhile toMutableList toList toCollection toByteArray toShortArray
    toCharArray toIntArray toLongArray toFloatArray toDoubleArray toBooleanArray
    indexOf lastIndexOf contains
""".split())
OVERFLOW = {"checkCountOverflow","checkIndexOverflow"}

def native_array(t):
    receiver=t["receiver"]
    if t["name"] in {"elementAt", "contentEquals", "contentHashCode", "fill", "toTypedArray"}:
        return True
    if receiver not in ARRAYS: return False
    if t["name"] in {"copyInto","copyOf","copyOfRange"}:return True
    return t["name"]=="plus"

def select(t):
    """Extra source families beyond the independently exercised audit selections."""
    name, path, params = t["name"], Path(t["path"]).name, t["params"]
    if path in {"UShort.kt","UByte.kt","UInt.kt","ULong.kt"} and name.startswith("toU"): return True
    if path in {"UnsignedCommon.kt","UStrings.kt"}: return True
    if path == "StringNumberConversions.kt" and name=="numberFormatError": return True
    if path == "Numbers.kt" and t["pkg"] == "kotlin":
        return True
    if t["pkg"]=="kotlin" and path in {"Library.kt","ArrayIntrinsics.kt"} and name not in {"enumValues", "enumValueOf"}:
        return True
    if path == "KotlinH.kt" and name != "lazy":
        return True
    if path == "MathH.kt":
        return True
    if t["pkg"] == "kotlin.text":
        if path == "TextH.kt" and name == "toString" and params==["Int"]: return True
        if path == "TextH.kt" and name in NATIVE_STRINGS | TEXT_SEARCH | {"regionMatches"}: return True
        if path == "Strings.kt":
            if name in {"indexOf","lastIndexOf","substringBefore","substringBeforeLast","substringAfter",
                        "substringAfterLast","removePrefix","removeSuffix","removeSurrounding",
                        "trim","trimStart","trimEnd","contentEquals","contentEqualsImpl","contentEqualsIgnoreCaseImpl",
                        "toBooleanStrict","toBooleanStrictOrNull"}: return True
            if name=="contains" and params[0]!="Regex": return True
            if name in {"indexOfAny","lastIndexOfAny"} and params[0]=="CharArray": return True
        if path == "Strings.kt" and name in {"lastIndex","regionMatchesImpl","isBlank","isEmpty","isNullOrBlank",
                                               "isNullOrEmpty","isNotBlank","isNotEmpty","startsWith","endsWith"}: return True
        if path == "Strings.kt" and name == "substring" and params==["Int","Int"]: return True
        if path == "_Strings.kt" and name == "all": return True
        if path == "Char.kt" and name in CHARACTER | CHAR_BRIDGES | {"equals","isSurrogate","digitToInt","digitToIntOrNull"}: return True
        if path == "TextH.kt" and name in STRING_NUMBERS | CHAR_BRIDGES | {"checkRadix","digitOf"}: return True
        if path == "StringNumberConversions.kt" and name.removesuffix("OrNull") in STRING_NUMBERS: return True
    if path == "CharCode.kt" and name == "Char":
        return True
    if path == "_Comparisons.kt" and name in ("minOf", "maxOf"):
        return "expect" in t["flags"]
    if t["pkg"]=="kotlin.collections":
        if path == "Collections.kt" and name in OVERFLOW | {"lastIndex","isNotEmpty","throwCountOverflow",
                                                             "throwIndexOverflow","optimizeReadOnlyList"}: return True
        if path == "Iterables.kt" and name == "collectionSizeOrDefault": return True
        if path == "_Collections.kt":
            if name == "elementAtOrElse" and "inline" not in t["flags"]: return False
            if name == "sumOf": return params[0].split(" -> ")[-1] in {"Int","Long","Double"}
            if name in COLLECTION_ALGORITHMS: return True
    if path == "_Arrays.kt":
        if "expect" in t["flags"]:
            return native_array(t) or name in {"copyInto","copyOf","copyOfRange"} or (name=="plus" and not params[0].startswith("Collection"))
        if name in ("contains", "indexOf", "lastIndexOf") and t["receiver"] not in ("FloatArray", "DoubleArray"): return True
        if name in ARRAY_ALGORITHMS: return True
        if name == 'takeWhile' and t['receiver'] in ARRAYS: return True
        if name == "sumOf" and params[0].split(" -> ")[-1] in {"Int","Long","Double"}: return True
        if name == "reverse": return True
        if name == "reversedArray" and t["receiver"] in ARRAYS: return True
    return False

def search_loops(fragment):
    """Keep Kotlin's bounds and matching logic, materialize neither progression."""
    first = "startIndex.coerceAtLeast(0)..endIndex.coerceAtMost(length)"
    last = "startIndex.coerceAtMost(lastIndex) downTo endIndex.coerceAtLeast(0)"
    setup=f"    val indices = if (!last)\n        {first}\n    else\n        {last}\n\n"
    assert setup in fragment
    def expand(match):
        body=match[1].replace("\n","\n    ")
        return f"if (last) {{\n            for (index in {last}) {{{body}\n            }}\n        }} else {{\n            for (index in {first}) {{{body}\n            }}\n        }}"
    out, count = re.subn(r"for \(index in indices\) \{(.*?)\n        \}",expand,fragment.replace(setup,""),flags=re.S)
    assert count==2
    return out

def kzig_implementations():
    # Same Kotlin PSI parser and matching key as the upstream inventory.
    from run import JAVA, CP, TOOLS, WORK, kotlin, execute
    work = WORK / "kzig-inventory"
    parser = WORK / "inventory"
    code = TOOLS / "Inventory.kt"
    if not (parser/"InventoryKt.class").exists() or (parser/"InventoryKt.class").stat().st_mtime < code.stat().st_mtime:
        kotlin("inventory",code)
    execute(JAVA,"-Xmx512m","-cp",str(parser)+os.pathsep+CP,"InventoryKt",CORE/"src",work,"--core")
    found = {}
    for line in (work/"inventory.jsonl").read_text().splitlines():
        file = json.loads(line)
        assert not file["errors"],file["path"]
        for d in file["declarations"]:
            if d["ownerIndex"]!=-1 or "actual" not in d["flags"]: continue
            identity = key({**d,"pkg":file["pkg"]})
            assert identity not in found, identity
            found[identity]=(file["path"], d["line"], "kzig")
    return found

def original_contracts(declarations):
    """Link the two levels of the audit by exact PSI declaration, not name."""
    audit = ROOT / "docs/stdlib-2.5.0/expect-all.csv"
    with audit.open(encoding="utf-8-sig",newline="") as source:
        by_url = {r["声明链接"]:r for r in csv.DictReader(source)}
    by_key = {key(d):(p,n,k) for d,p,n,k in declarations if "actual" in d["flags"]}
    local=kzig_implementations()
    assert not set(local).intersection(by_key)
    by_key.update(local)
    lines = ["id\tlayer\tpriority\tpackage\texpect_path\texpect_line\tprovider\tactual_path\tactual_line\tsignature"]
    for d,p,n,k in declarations:
        if k!="expect": continue
        row = by_url[github(d)]
        where, line, kind = by_key.pop(key(d))
        provider = {"actual":"upstream", "adapted-actual":"adapted", "kzig":"kzig"}[kind]
        fields = (row["ID"], d["layer"], row["建议批次"], d["pkg"], p, n, provider, where, line, signature(d))
        lines.append("\t".join(map(str,fields)))
    assert not by_key, by_key
    return ("\n".join(lines[:1]+sorted(lines[1:]))+"\n").encode()

def throwable_members(top, members):
    """Retain overloads even when the type itself is implemented by the compiler."""
    with (ROOT/"docs/stdlib-2.5.0/expect-all.csv").open(encoding="utf-8-sig", newline="") as source:
        contracts = {r["声明链接"]: r["ID"] for r in csv.DictReader(source)}
    classes = {(t["path"], t["name"]): contracts[github(t)] for t in top
               if t["pkg"] == "kotlin" and t["kind"] == "class" and "expect" in t["flags"]
               and (t["path"] in ("commonMain/kotlin/ExceptionsH.kt", "commonMain/kotlin/Throwable.kt")
                    or t["layer"] == "nativeWasmMain" and t["name"] == "OutOfMemoryError")}
    rows = []
    for group in members.values():
        for m in group:
            contract = classes.get((m["path"], m["parent"]))
            if contract:
                rows.append((contract, m["parent"], m["kind"], ",".join(m["params"]), signature(m),
                             m["repoPath"], m["line"]))
    assert set(classes.values()) == {row[0] for row in rows}
    header = "id\towner\tkind\tparameters\tsignature\tupstream_path\tupstream_line\n"
    return (header + "".join("\t".join(map(str, row)) + "\n"
                            for row in sorted(rows, key=lambda r: (r[0], r[-1])))).encode()

def main(check):
    files, top, members = parse()
    with (ROOT/"docs/stdlib-2.5.0/verified.csv").open(encoding="utf-8-sig") as stream:
        verified = list(csv.DictReader(stream))
    ids = {r["上游位置"] for r in verified}
    for row in verified:
        for line in row["同文件依赖行号"].split(", "):
            if line: ids.add(row["上游位置"].rsplit(":", 1)[0]+":"+line)
    from_native = {key(t):t for t in top if t["layer"]=="nativeMain" and "actual" in t["flags"]}
    portable = {key(t):t for t in top if t["layer"]=="nativeWasmMain" and "actual" in t["flags"]}
    nonjvm = {key(t):t for t in top if t["layer"]=="commonNonJvmMain" and "actual" in t["flags"]}
    groups = defaultdict(list)
    for t in top:
        if t["layer"] != "commonMain": continue
        position = t["path"]+":"+str(t["line"])
        if position not in ids and not select(t): continue
        ids.discard(position)
        groups[t["path"]].append(t)
        if t["pkg"]=="kotlin" and Path(t["path"]).name=="Library.kt" and t["name"] not in {"arrayOf","arrayOfNulls"}:
            implementation=from_native[key(t)]
            groups[implementation["path"]].append(implementation)
        if Path(t["path"]).name in {"UnsignedCommon.kt","CharCode.kt"} and "expect" in t["flags"]:
            implementation=from_native[key(t)]
            groups[implementation["path"]].append(implementation)
        if t["name"] in OVERFLOW:
            implementation=portable[key(t)]
            groups[implementation["path"]].append(implementation)
        if "expect" in t["flags"] and t["pkg"]=="kotlin.text":
            if t["name"] in CHARACTER:
                implementation=nonjvm.get(key(t)) or portable[key(t)]
                groups[implementation["path"]].append(implementation)
            if t["name"] in STRING_NUMBERS | NATIVE_STRINGS | {"digitOf","toString"}:
                implementation=from_native[key(t)]
                groups[implementation["path"]].append(implementation)
        # Keep JVM rounding semantics for values one ulp below 0.5 and large odd integers.
        if ("expect" in t["flags"] and t["pkg"]=="kotlin.math" and key(t) in portable
                and t["name"] not in {"roundToInt","roundToLong"}):
            shared = portable[key(t)]
            groups[shared["path"]].append(shared)
        if "expect" in t["flags"] and (Path(t["path"]).name=="_Comparisons.kt" or
                                         Path(t["path"]).name=="_Arrays.kt" and native_array(t)):
            native = from_native[key(t)]
            groups[native["path"]].append(native)
    for declarations in members.values():
        for d in declarations:
            if (d["layer"]=="commonMain" and d["parent"]=="AbstractList.Companion"
                and d["name"] in {"checkBoundsIndexes","checkRangeIndexes"}):
                groups[d["path"]].append(d)
    for t in top:
        if t["layer"] == "nativeWasmMain" and t["pkg"] == "kotlin" and t["name"] == "assert":
            groups[t["path"]].append(t)
        if t["layer"] in ("nativeMain","nativeWasmMain") and t["name"]=="OutOfMemoryError":
            groups[t["path"]].append(t)
        if t["layer"]=="nativeMain" and t["path"].endswith("/text/Strings.kt") and t["name"] in {"compareToIgnoreCase","unsafeRangeEqualsIgnoreCase"}:
            groups[t["path"]].append(t)
        if t["layer"]=="nativeWasmWasiMain" and t["name"]=="unsafeStringFromCharArray":
            groups[t["path"]].append(t)
        if t["layer"]=="commonNonJvmMain" and t["path"].endswith("/text/UnicodeProperties.kt") and t["name"]!="getCategoryValue":
            groups[t["path"]].append(t)
        if t["layer"]=="nativeWasmMain" and Path(t["path"]).name in TABLES:
            groups[t["path"]].append(t)
        if t["layer"]=="nativeMain" and t["path"].endswith("/text/CharNative.kt") and t["name"]=="digits":
            groups[t["path"]].append(t)
        if t["path"].endswith("/generated/_ArraysNative.kt") and t["receiver"] in ARRAYS and t["name"]=="copyOfUninitializedElements":
            groups[t["path"]].append(t)
        if t["layer"]=="nativeWasmMain" and t["name"]=="checkCopyOfRangeArguments":
            groups[t["path"]].append(t)
    assert not ids, sorted(ids)
    index = ["sdk_path\tline\tupstream_path\tupstream_line\tkind\tsignature"]
    expected = {}
    declarations = []
    inventory = {f["path"]:f for f in files}
    for path, ds in sorted(groups.items()):
        raw = (SRC/path).read_text().encode("utf-16le")
        def part(a,b):return raw[a*2:b*2].decode("utf-16le")
        layer = ds[0]["layer"]
        native = layer!="commonMain" and not any("expect" in d["flags"] for d in ds)
        if layer=="nativeWasmMain" and not native: dest = "common/nativeWasm/"+Path(path).name
        elif layer=="nativeWasmWasiMain": dest = "common/nativeWasmWasi/"+Path(path).name
        elif not native: dest = "common/"+path.removeprefix("commonMain/")
        elif layer=="nativeMain": dest = "actual/native/"+Path(path).name
        elif layer=="commonNonJvmMain": dest = "actual/shared/nonJvm/"+Path(path).name
        else: dest = "actual/shared/"+Path(path).name
        assert CORE/"src"/dest not in expected, dest
        source = ds[0]["repoPath"]
        text = ("// kZig extracts selected declarations from Kotlin v2.5.0. See upstream/origins.tsv.\n"
                "// Original: "+source+" @ "+COMMIT+"\n"+part(0,inventory[path]["declarations"][0]["start"]).rstrip()+"\n")
        # Imports of the omitted C++ intrinsics cannot enter the bootstrap frontend.
        text = re.sub(r"^import kotlin\.(native\.internal\.|experimental\.ExperimentalNativeApi).*\n","",text,flags=re.M)
        if source.endswith("/kotlin/Assertions.kt"):
            # Only the omitted Native assertion-mode intrinsics use this annotation.
            text = text.replace("import kotlin.internal.UsedFromCompilerGeneratedCode\n", "")
        for d in sorted(ds,key=lambda x:x["start"]):
            text+="\n"
            line=text.count("\n")+d["line"]-part(0,d["start"]).count("\n")
            kind="actual" if "actual" in d["flags"] else "helper" if native else "expect" if "expect" in d["flags"] else "common"
            fragment=part(d["start"],d["end"])
            # The bootstrap does not define AbstractList itself. Rehome only
            # the two pure range guards, point their callers at those helpers.
            if d["name"]=="indexOf" and d["pkg"]=="kotlin.text" and d["visibility"]=="private":
                fragment=search_loops(fragment)
                kind="adapted-common"
            elif "AbstractList.check" in fragment:
                fragment=fragment.replace("AbstractList.check","kotlin.collections.check")
                kind="adapted-"+kind
            elif d["parent"]=="AbstractList.Companion":
                kind="lifted-helper"
            index.append(f"{dest}\t{line}\t{source}\t{d['line']}\t{kind}\t{signature(d)}")
            declarations.append((d,dest,line,kind))
            text+=fragment+"\n"
        expected[CORE/"src"/dest]=text.encode()
    expected[CORE/"upstream/origins.tsv"]=("\n".join(index)+"\n").encode()
    expected[CORE/"upstream/contracts.tsv"]=original_contracts(declarations)
    expected[CORE/"upstream/throwables.tsv"]=throwable_members(top, members)
    for notice in ["LICENSE.txt","NOTICE.txt","COPYRIGHT.txt"]:
        expected[CORE/"upstream"/notice]=(SRC/"repo/license"/notice).read_bytes()
    for p,data in expected.items():
        if check:
            assert p.read_bytes()==data, p
        else:
            p.parent.mkdir(parents=True,exist_ok=True)
            p.write_bytes(data)
    actual=set((CORE/"src/common").rglob("*.kt")) | set((CORE/"src/actual/native").rglob("*.kt")) | set((CORE/"src/actual/shared").rglob("*.kt"))
    assert actual=={p for p in expected if p.suffix==".kt"}, actual-set(expected)
    print("Verified" if check else "Extracted",len(index)-1,"declarations from",len(groups),"Kotlin files")

if __name__=="__main__":
    args=argparse.ArgumentParser()
    args.add_argument("--check",action="store_true")
    main(args.parse_args().check)
