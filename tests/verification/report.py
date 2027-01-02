#!/usr/bin/env python3
"""Assemble a run-specific summary only after all Gradle verification dependencies pass."""
import argparse
import csv
import datetime
import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "build"
REPORT = BUILD / "reports/kzig"


def require(ok, why):
    if not ok:
        raise RuntimeError(why)


def digest(path):
    hasher = hashlib.sha256()
    with path.open("rb") as source:
        for data in iter(lambda: source.read(1 << 20), b""):
            hasher.update(data)
    return hasher.hexdigest()


def archive(path):
    return dict(file=path.relative_to(ROOT).as_posix(), size=path.stat().st_size, sha256=digest(path))


def host_counts(idea):
    counts = {}
    for directory in ("compiler", "tools"):
        for path in sorted((ROOT / directory).glob("**/build/test-results/test/TEST-*.xml")):
            module = path.relative_to(ROOT).as_posix().split("/build/")[0]
            if module == "tools/intellij-plugin" and not idea:
                continue
            root = ET.parse(path).getroot()
            require(not int(root.get("failures", "0")) and not int(root.get("errors", "0")), f"failed suite {path.name}")
            passed = int(root.get("tests")) - int(root.get("skipped", "0"))
            counts[module] = counts.get(module, 0) + passed
    require({"compiler/driver", "tools/cli", "tools/gradle-plugin"} <= counts.keys(), "missing JVM test results")
    if idea:
        require("tools/intellij-plugin" in counts, "missing optional SDK tests")
    return counts


def firmware_results(boot, folder="platform"):
    result = []
    for target, name, marker in (
        ("x86_64-uefi", "x86_64-esp/EFI/BOOT/BOOTX64.EFI", "KZIG_UEFI_OK 42"),
        ("aarch64-uefi", "aarch64-esp/EFI/BOOT/BOOTAA64.EFI", "KZIG_UEFI_OK 42"),
        ("aarch64-bare", "kernel.elf", "KZIG_BARE_OK 42"),
    ):
        item = archive(BUILD / folder / name)
        if boot:
            require(marker.encode() in (BUILD / folder / (target + ".log")).read_bytes(), "missing " + marker)
        result.append(dict(**item, target=target, result="qemu" if boot else "linked"))
    return result


def diff_counts():
    results = {}
    for name in ("Int", "Data", "Enums", "Erased", "ErasedText", "Inline", "Messages", "Optional", "TypeArguments", "GraphWalk", "Parse"):
        prefix = "" if name == "Int" else name + "-"
        data = (BUILD / "differential" / (prefix + "jvm.txt")).read_bytes()
        for mode in ("Debug", "ReleaseFast"):
            path = BUILD / "differential" / (prefix + mode + ".txt")
            require(data and path.read_bytes() == data, f"differential evidence differs for {name} {mode}")
        results[name] = len(data.splitlines())
    return results


def rows(path):
    with path.open(encoding="utf-8") as source:
        return list(csv.DictReader(source))


def core_results():
    folder = BUILD / "core-sdk"
    info = json.loads((folder / "results.json").read_text())
    fingerprint = info["library"]["sha256"]
    require(info["modes"] == ["Debug", "ReleaseFast"], "missing Core mode")
    for name in ("managed","arena","strict","numbers","unsigned","arrays","extrema","characters","edges","collections","factories","text","overloads","abi","diagnostics","exceptions","search","limits","hosted_sdk"):
        require(info[name]["comparisons_per_mode"] > 0, "missing Core validation for " + name)
    for path in (ROOT / "sdk/core/build/sdk/core.klib", folder / "rebuilt.klib", folder / "from-sources.klib"):
        require(digest(path) == fingerprint, f"Core library changed during verification: {path}")
    for platform in ("platform-core", "platform-isolated"):
        for name in ("x86_64-uefi","aarch64-uefi","kernel"):
            index = json.loads((BUILD / platform / (name + ".kzig.json")).read_text())
            require(index["coreFingerprint"] == fingerprint and index["sdkBindings"], "SDK mismatch in " + name)
            if platform=="platform-isolated":
                require("isolated" in index["capabilities"] and "local-gc" not in index["capabilities"],
                        "expected a strict arena without GC in "+name)
    info["comparisons_per_mode"] = sum(result["comparisons_per_mode"] for result in info.values()
        if isinstance(result, dict) and "comparisons_per_mode" in result)
    info["coverage_file"] = archive(folder / "coverage.tsv")
    return info


def collect(options):
    normal, stress = [json.loads((BUILD / folder / "results.json").read_text())
                      for folder in ("native", "native-stress")]
    require(not normal["stress"] and stress["stress"], "expected the ordinary and stress lanes")
    for key in ("programs", "runtime_tests", "host", "zig"):
        require(normal[key] == stress[key], f"{key} differs across native lanes")
    direct, direct_stress = [json.loads((BUILD / folder / "results.json").read_text())
                             for folder in ("native-direct", "native-stress-direct")]
    require(not direct["stress"] and direct_stress["stress"], "expected ordinary and stress driver runs")
    for key in ("runtime_tests", "host", "zig"):
        require(direct[key] == direct_stress[key] == normal[key], f"{key} differs across driver and source runs")
    require(direct["programs"] == direct_stress["programs"], "inconsistent driver coverage")
    for mode, programs in normal["programs"].items():
        require(set(programs) <= set(direct["programs"][mode]), f"missing driver coverage for {mode}")
    hosted = rows(BUILD / "hosted/matrix.csv")
    require(len(hosted) == 6, "missing hosted build")
    targets = rows(BUILD / "targets/matrix.csv")
    require(len({(t["targetArch"], t["targetOS"], t["targetLib"]) for t in targets}) == len(targets) == 30,
            "incomplete or duplicate target combinations")
    require(all(int(t["object_bytes"]) > 0 for t in targets), "empty target object")
    for target in hosted:
        if "-linux-" in target["target"] and options.linux_boot:
            require(target["result"] == "qemu-linux", "Linux boot missing")
            log = BUILD / "hosted" / (target["target"].split("-")[0] + "-linux.log")
            target["passed_processes"] = log.read_bytes().count(b"PASS /")
            require(target["passed_processes"] > 0, "missing guest process evidence")
    packages = [archive(ROOT / f"tools/cli/build/distributions/kzig-{options.version}.zip"),
                archive(BUILD / f"distributions/kzig-{options.version}-source.zip")]
    if options.idea:
        packages.append(archive(ROOT / f"tools/intellij-plugin/build/distributions/kzig-inlays-{options.version}.zip"))
    return dict(generated_utc=datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
                version=options.version, host=normal["host"], zig=normal["zig"],
                jvm=host_counts(options.idea), zig_runtime=normal["runtime_tests"],
                programs_per_lane=normal["programs"], driver_programs_per_lane=direct["programs"],
                native_lanes=["ordinary", "gc-stress"],
                differential_per_mode=diff_counts(), hosted=hosted, firmware=firmware_results(options.boot),
                core=core_results(), core_firmware=firmware_results(options.boot, "platform-core"),
                isolated_firmware=firmware_results(options.boot, "platform-isolated"),
                profiles=rows(BUILD / "profiles/measurements.csv"), targets=targets, packages=packages)


def render(info):
    programs = sum(len(values) for values in info["programs_per_lane"].values()) * len(info["native_lanes"])
    driver_programs = sum(map(len, info["driver_programs_per_lane"].values())) * len(info["native_lanes"])
    sdk = info["core"]
    coverage = sdk["coverage"]
    rows = [f'# kZig {info["version"]} 本地验收', '',
            f'{info["generated_utc"]} · {info["host"]} · Zig {info["zig"]}', '',
            '| 项目 | 通过数量 |', '|---|---:|',
            f'| JVM 测试 | {sum(info["jvm"].values())} |',
            f'| Zig 运行时用例，按唯一用例计 | {sum(info["zig_runtime"].values())} |',
            f'| 目标配置，已编译并检查目标文件格式和架构 | {len(info["targets"])} |',
            f'| 独立 Driver，常规与压力两轮，分别 Debug 和 ReleaseFast | {driver_programs} |',
            f'| Zig 源码对照，常规与压力两轮，分别 Debug 和 ReleaseFast | {programs} |',
            f'| 与 Kotlin/JVM 逐行比对，每种模式 | {sum(info["differential_per_mode"].values()):,} |',
            f'| Core SDK 对照，每种模式 | {sdk["comparisons_per_mode"]:,} |',
            f'| Core SDK 绑定，按源位置和签名去重 | {coverage["linked"]:,} / {sdk["library"]["functions"]:,} |',
            f'| K2 已配对的 expect 与 actual | {coverage["actuals"]:,} |', '',
            'Core 数值用例对部分数学函数允许至多 4 ULP 误差。字符表以同一份上游实现的 JVM 结果为准。',
            f'KLIB 的 SHA-256 为 `{sdk["library"]["sha256"]}`。', '',
            '压力轮会给允许 GC 的程序增加 `--gc-stress`，显式 `--no-gc` 样例保留无 GC 配置。', '',
            '| 目标 | 文件字节 | 验收方式 |', '|---|---:|---|']
    labels = {"native": "本机运行", "rosetta": "Rosetta 运行", "qemu-linux": "QEMU Linux",
              "qemu": "QEMU 引导", "linked": "已链接并检查文件格式"}
    core_targets = [dict(item,target=item["target"]+" (Core)") for item in info["core_firmware"]]
    core_targets += [dict(item,target=item["target"]+" (4 KiB Arena)") for item in info["isolated_firmware"]]
    for item in info["hosted"] + info["firmware"] + core_targets:
        status = labels[item["result"]]
        if "passed_processes" in item:
            status += f'，{item["passed_processes"]} 次进程校验'
        size = int(item["bytes"] if "bytes" in item else item["size"])
        rows.append(f'| {item["target"]} | {size:,} | {status} |')
    rows.extend(['', '## 发行文件', '', '以下路径相对仓库根目录。摘要算法为 SHA-256。', ''])
    for item in info["packages"]:
        rows.append(f'- `{item["file"]}`，{item["size"]:,} B，`{item["sha256"]}`')
    rows.extend(['', '结果的范围限于本次选择的工具链、程序与测试配置。运行时序测试不能证明所有并发交错都安全。', ''])
    return "\n".join(rows)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--version", required=True)
    parser.add_argument("--boot", action="store_true")
    parser.add_argument("--linux-boot", action="store_true")
    parser.add_argument("--idea", action="store_true")
    info = collect(parser.parse_args())
    REPORT.mkdir(parents=True, exist_ok=True)
    markdown = render(info)
    for name, text in (("summary.md", markdown), ("evidence.json", json.dumps(info, indent=2, ensure_ascii=False) + "\n")):
        temporary = REPORT / (name + ".tmp")
        temporary.write_text(text, encoding="utf-8")
        temporary.replace(REPORT / name)
    print(markdown)
    print("Evidence:", REPORT)


if __name__ == "__main__":
    main()
