# Kotlin 2.5.0 标准库审计工具

[分析结论](../../docs/stdlib-2.5.0.md) · [逐项待适配表](../../docs/stdlib-2.5.0/actual-required.csv)

使用 JDK 21、现有 kZig CLI 构建、Python 3.10+、Git 以及本机的 Zig 0.17.1、cc 和 nm。原生用例在 macOS arm64 上验证。在项目根目录运行。编译输出放在 build 下，工具不会修改已安装的 kZig、上游源码或编译器源文件。

```sh
./gradlew :tools:cli:installDist
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export ZIG="$PWD/.kzig/toolchains/zig-aarch64-macos-0.17.1/zig"
python3 tests/stdlib/run.py --stage sources
python3 tests/stdlib/run.py
```

外部机器将 JAVA_HOME 和 ZIG 指向可用路径。首次取源码时显式执行 `python3 tests/stdlib/run.py --fetch --stage sources`。默认只读本地副本。目录为 `.kzig/upstream/kotlin-stdlib-2.5.0/`，可通过 SDK_INPUT 覆盖。Git 仓库放在 repo 子目录，按固定标签稀疏检出标准库、Native 对应实现与许可证。另按发布元数据下载公共源码包、JVM 源码包和多平台元数据。许可证和上游版权声明在 repo/license。

## 可分别执行的阶段

通过 `--stage` 选择，依赖上一步的文件时按下表顺序运行。先用独立目录复跑时，设置 `SDK_WORK` 为绝对路径。默认使用 `build/stdlib-audit`。分析过程中会重复启动编译器和本机工具，完整运行可能需要较长时间。

| 阶段 | 操作与边界 |
|---|---|
| sources | SHA-256、提交、文件内容和版本号替换校验。没有此参数时也会在正式各阶段开始前校验 |
| metadata | [PSI 与 KLIB](Inventory.kt) 解析、KotlinMetadataCompiler 分层编译和 [FIR 引用图](DependencyGraph.kt)。两层 Native 共享集使用 Native 目标语义 |
| files | [原版和隔离版驱动](Probe.kt)逐个编译 217 + 18 个源文件。实验前端开关见 [probe_frontend.py](probe_frontend.py) |
| slices | [拆出 4,535 个非 expect 顶层声明](slices.py)，保留原文件前导部分、包名和导入。通过 [force_zig.py](force_zig.py) 强制分析声明并用 nm 检查符号。仅当源码、编译器和配置完全未变时，可用 `--resume-slices` 接续完整批次 |
| consumers | [生成 353 个调用样本](consumers.py)，同时验证 JVM 结果、原生结果、标记命中。对缺失依赖和同名内建函数分别重试。各次实验的样本有交集 |
| combined | [源码优先试验](source_first.py)和[合并编译](combined.py)。267 个函数同模块验证原包名与未改动的上游声明，另测 Arena 和显式拒绝用例 |
| report | 用 [model.py](model.py) 与 [report.py](report.py) 计算分组、生成 CSV，再生成独立 HTML 并[验证](verify.py)源码、调用结果和清单守恒 |

本机正式编译器拒绝随意声明 kotlin 包。测试脚本仅对固定上游输入编译前端副本，依次开启 allowKotlinPackage 以及友元访问、stdlibCompilation 和实验特性。源码优先的对照只调整另一份临时 lowering 副本的调用选择。不要从外部接收不可信源码或把这些开关推广到普通业务模块。

报告目录 `build/reports/stdlib-2.5.0/`。其中 common.csv 包含 5,252 项，dependencies.csv 使用相同 ID。E 开头表示 expect，d 开头表示其他声明。expect-all.csv 包括所有四层，actual-required.csv 只列最终仍需目标满足的契约。独立用例的 raw、mark 分别是未修改声明和计数声明，首次单项验证列与后面的联合验证结果需要区分。

全部阶段完成后，运行 `python3 -B tests/stdlib/bundle.py` 可以在 `build/reports/` 中生成上游源码和分析材料两个 ZIP。前者包含稀疏检出的工作树文件和发行物，不包含 Git 历史。后者附带 JVM 基准数据以及三组未标记和已标记的执行记录。
