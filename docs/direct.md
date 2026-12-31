# 直接构建原生程序

[编译管线](architecture.md) · [第一版 AST 实验](zig-ast.md) · [验证入口](../gradle/verification.gradle.kts)

原生构建统一使用[独立 Compiler Driver](standalone-driver.md)。它直接使用未修改的 Zig 0.17.1 源码。

`build-exe`、`build-obj`、`build-lib` 和 `emit-bc` 从 Kotlin 输入生成目标文件。应用代码不经过 Zig 源码文件、源码渲染器或带整份源码的 `.kzast`。`compile` 保留原有默认行为，以便独立检查生成的源码。

## 准备工具链

需要 JDK 21、Python 3.12 或更高版本，以及 [Zig 0.17.1](https://ziglang.org/download/)。在仓库根目录运行一次以下命令。

```sh
export ZIG=/path/to/zig
./gradlew :tools:cli:installDist
KZIG_HOME="$PWD/tools/cli/build/install/kzig"
python3 "$KZIG_HOME/share/kzig/ast/prepare.py"
KZIG="$KZIG_HOME/bin/kzig"
```

[准备脚本](../tools/native/prepare.py)校验宿主编译器版本，从 Zig 官网读取固定版本的源码归档并核验 SHA-256，核验上游源码树在构建 `kzig-driver` 前后的摘要一致。已有归档可以用 `--archive /path/to/zig-0.17.1.tar.xz` 离线构建。脚本不改动原有 Zig 安装。源码树中的 `python3 tools/native/prepare.py` 使用相同逻辑。

默认工具链目录为当前目录下的 `.kzig`。跨项目使用时，先把 `KZIG_TOOLCHAIN_HOME` 设为固定绝对目录，准备与构建使用相同设置。脚本保存宿主 Zig 和标准库路径。`KZIG_DRIVER` 可指定独立 Driver 的可执行文件路径，`ZIG`、`ZIG_LIB_DIR` 可覆盖宿主 Zig 及其库目录。两个阶段均尊重已设置的 `ZIG_LOCAL_CACHE_DIR` 和 `ZIG_GLOBAL_CACHE_DIR`。

**升级提示**　索引树已升级至 `kzig-ast-v3`。从旧版升级时重新运行准备脚本安装独立 Driver，并从 Kotlin 输入重新生成 `.kza`。工具会拒绝旧版树。

## 构建

```sh
"$KZIG" build-exe examples/hello -O ReleaseFast -o build/hello-app
build/hello-app
"$KZIG" build-obj tests/testData/inputs/Sample.kt --emit-header -o build/sample.o
"$KZIG" build-lib tests/testData/inputs/Sample.kt -o build/libsample.a
"$KZIG" emit-bc tests/testData/inputs/Sample.kt -o build/sample.bc
"$KZIG" build-obj examples/uefi --target=x86_64-uefi-none --nostd \
  --no-gc --no-runtime --no-exceptions --single-threaded -O ReleaseSmall -o build/firmware.obj
```

- 默认优化模式为 `Debug`，也支持 `ReleaseSafe`、`ReleaseFast` 和 `ReleaseSmall`。`build-lib` 构建静态库。`emit-bc` 生成对象模块的优化前 LLVM 位码。
- `--link FILE` 可重复提供已编译的对象或库。`-lc` 选择 libc，`-fPIC` 请求位置无关代码。`-mcpu=CPU` 向两个阶段传递一致的 CPU 设置。`-fcompiler-rt` 让 Zig 添加目标侧支持例程。目标、SDK、KLIB 缓存、布局、函数特化、GC 和诊断设置沿用 `compile` 的开关。
- `-o` 指定最终文件。`--emit-header` 与 `--emit-index` 可在 Kotlin 输入阶段一起请求。原生工具成功后统一提交二进制和辅助文件，失败时保留原有产物。默认的中间索引树与位码仅存在于本次作业的临时目录。
- 需要保留中间表示时可分两步构建。对预先生成的树使用相同的目标配置，布局和能力选择已经在 Kotlin 输入阶段完成。

```sh
"$KZIG" compile tests/testData/inputs/Sample.kt --zig-backend=direct \
  --emit-header -o build/sample.kza
"$KZIG" build-obj build/sample.kza -O ReleaseFast -o build/sample.o
```

## 直接构树

1. [模块输出器](../compiler/backend/zig/src/main/kotlin/org/kzig/zig/ZigEmitter.kt)从完成布局和特化的物理函数构造[应用 AST](../compiler/backend/zig/src/main/kotlin/org/kzig/zig/ZigAst.kt)。函数体、ABI 包装、目标检查、类型表、快照、显示函数、任务帧和入口均使用结构化节点。没有原样插入代码的节点，新增 IR 操作必须补全降级分支。
2. [遍历器](../compiler/backend/zig/src/main/kotlin/org/kzig/zig/ZigTokens.kt)将节点写成后序表、词元字典和索引流。`kzig-ast-v3` 文件头只携带线程配置和所选 Runtime 单元名。节点区间以零为起点，不包括终点。字典索引从 1 开始，0 表示换行。显式选择源码查看模式时，同一棵树交给文本打印器。
3. [Zig 适配器](../compiler/backend/zig/src/main/zig/AstBridge.zig)对每种拼写分类一次，直接构造 `std.zig.Ast` 的节点和额外索引。应用根节点必须覆盖整个索引流，缺失节点、旧版格式和文本片段标记都不能回退到 Parser。Zig 的诊断和 `Ast.tokenSlice` 仍需进程内的词元缓冲区。
4. [编译器入口](../compiler/backend/zig/src/main/zig/CompilerInput.zig)将应用树交给 AstGen。[独立 Driver](../tools/native/driver/Driver.zig)将应用 AST 和 ZIR 注入根模块，调用 Zig 的语义分析、AIR 和优化前位码生成阶段。[CLI](../tools/cli/src/main/kotlin/org/kzig/cli/NativeBuild.kt)通过 `-fllvm -fno-emit-bin --verbose-llvm-bc` 接收位码，再由原版 Zig 负责后续优化、机器码与链接。该接口绑定 Zig 0.17.1。
5. 嵌入式调用使用 `CompilerOptions(zigBackend = ZigBackend.DIRECT, outputName = "app.kza")`，不启动外部进程。应用树是同版工具链的内部构建产物，保留名称和字面量，只应接收受信任的输入。

## Runtime ZIR

Runtime 继续由 Zig 编写。[模块选择](../compiler/backend/zig/src/main/kotlin/org/kzig/zig/RuntimePlan.kt)只取决于服务集合和线程配置。应用通过 `@import("kzig_runtime")` 引用公开符号。监视器与动态显示等依赖具体应用的回调通过根模块解析。应用的类型编号、函数和布局不写入共享的 Runtime 文件。

普通构建会自动复用 Zig 的 ZIR 缓存。要在正式构建之前准备缓存，可以只读取索引树的文件头。

```sh
"$KZIG" compile examples/hello --zig-backend=direct -o build/hello.kza
"$KZIG" precompile-runtime build/hello.kza
"$KZIG" build-exe build/hello.kza --runtime-stats -O ReleaseFast -o build/hello-app
```

- `module none` 表示程序不需要 Runtime。其他情况会报告内容摘要。
- Driver 在 Zig 更新模块后检查 Runtime 的 ZIR 和 AST。仅保留 ZIR 时报告 `zir-hit`，同时持有 AST 时报告 `parse`。诊断期间重新加载 AST 也会计入 `parse`。
- 编译器打包时准备单线程资源。首次使用某个组合时，按内容摘要在 `KZIG_TOOLCHAIN_HOME/runtime/0.17.1-kzig.driver.1` 下发布 `kzig_runtime.zig`。并发进程在写入前加锁并二次校验，命中时保持文件身份与修改时间。Zig 按工具版本及文件路径管理自己的 `z/` 缓存。更改 Runtime 内容会选择新的路径，丢失或截断 ZIR 会触发重建。
- 复用限于 Runtime 的解析和 AstGen。每个应用仍需生成自己的 ZIR，目标相关的语义分析、泛型实例化、优化和链接仍由各次构建执行。ZIR 是可丢弃的本地缓存，不能当成稳定的跨版本库协议。

## 验证

```sh
./gradlew check checkDistribution checkZigDirect checkZigDirectGcStress
```

[单步构建](../tests/native/direct_build.py)检查 Kotlin 入口、C 调用、LLVM 位码、跨平台对象、Windows 双架构控制台程序链接、无效输入拒绝及旧输出保留。[原生测试](../tests/native/run.py)直接消费 `.kza`，测试用的 C 观察函数通过追加完整的声明子树接入。生成目录中出现 `.zig` 或 `.kzast` 会导致直接构建检查失败。

完成常规和 GC 压力两轮后，可以直接对 Driver 产物检查 C11、C++20 头文件，用 ASan 和 UBSan 检查 C 调用方，并重复执行并发和内存用例。

```sh
python3 tests/native/headers.py --direct --sanitize
python3 tests/native/headers.py --direct --sanitize --stress
python3 tests/native/soak.py --direct
python3 tests/native/soak.py --direct --stress
```

以下附加测试复用已有的 JVM 和 SDK 参考数据。首次生成参考数据时运行 `./gradlew checkDifferential checkCoreSdk`。直接路径只读取所需样例、调用方和参考结果。

```sh
python3 tests/native/ast_corpus.py --zig-direct
python3 tests/native/direct_extra.py
python3 tests/native/runtime_matrix.py
```

独立的[对照工具](../tests/native/direct_compare.zig)需要[查看模式](zig-ast.md)生成的同版参考文件。执行 `python3 tests/native/direct_compare.py` 时会剔除查看模式的 Runtime 前缀和直接模式的模块限定符，再逐一比较应用词元。测试另外用 Zig Parser 解析带限定符的词元缓冲区，对比两条路径的 ZIR 指令种类和字符串表。测试专用的参照解析不会进入原生构建。

[逐程序记录](measurements/structural-ast-20261230.csv)覆盖 101 个任务。共构造 778,560 个应用节点事件，1,599,230 个词元和 1,137,662 条应用 ZIR 指令。直接路径交给应用 Parser 的词元为零。索引树总计 26,821,549 字节，大于[上一版](measurements/direct-20261229.csv)的 14,305,774 字节。新格式显式记录了之前被模板省略的子树。字节数不代表峰值内存或编译时间。

[缓存验证](../tests/native/runtime_cache.py)检查跨应用命中、并发首次发布、TLS 变体、缓存截断和 Runtime 文件损坏。[全量测试](../tests/native/runtime_matrix.py)在独立缓存目录中进行两轮实验，记录见[Runtime ZIR 统计](measurements/runtime-zir-20261230.csv)。

| 101 个输入 | 解析 Runtime | 读取缓存 ZIR | 无 Runtime |
|---|---:|---:|---:|
| 空缓存起步，逐一预编译 | 55 | 34 | 12 |
| 复用缓存，实际编译到 LLVM 位码 | 0 | 89 | 12 |

热编译检查了每份位码的文件头和 ZIR 的缓存键、文件大小及修改时间。89 次命中均未触发诊断重解析。两个进程同时首次构建同一新配置时，只有一个进程执行解析。55 份 ZIR 共计 8,826,447 字节。统计只覆盖 kZig Runtime，未包含 Zig 标准库和应用自己的语义分析。该实验没有测量整体编译提速。

独立 Driver 的[切换对照记录](standalone-driver.md)使用 macOS arm64、JDK 21 和 Zig 0.17.1。原生回归通过独立的 CLI 副本运行，避免安装包更新干扰进行中的作业。

| 范围 | 验证结果 |
|---|---|
| 主机测试 | 239 项通过，无跳过 |
| 原生回归 | Debug 和 ReleaseFast 各 53 项通过，另有 31 项 Zig 运行时测试 |
| 随机输入和 SDK | 每种优化模式 18 组通过，包含托管内存、普通 Arena 和严格 Arena |
| 附加程序 | 14 组泛型工作负载通过独立校验，10 个应用的运行输出与 JVM 一致 |
| 输出检查 | 直接构建的原生、SDK、附加程序和平台测试目录中均未发现应用 `.zig` 或 `.kzast` |

## 跨目标、固件与裸机

[目标矩阵](../tests/platform/targets.py)通过 Driver 检查 30 种目标配置和 6 种无效组合。[宿主程序](../tests/platform/hosted.py)覆盖两种架构的 Linux、macOS 和 Windows。以下第二条命令的两个可选开关分别需要[Linux 来宾和 Rosetta](platforms.md)。Windows 只检查链接和可执行文件格式。

```sh
python3 tests/platform/targets.py --direct
python3 tests/platform/hosted.py --direct --linux-boot --rosetta
```

[平台脚本](../tests/platform/run.py)把直接生成的 kZig 对象与仓库内手写的 UEFI 入口或裸机启动代码链接，再使用 QEMU 的 TCG 模式运行。QEMU 和 EDK2 的目录配置见[平台说明](platforms.md)。

```sh
python3 tests/platform/run.py --direct --boot
python3 tests/platform/run.py --direct --core --boot
python3 tests/platform/run.py --direct --isolated --boot
```

2026-12-30 UTC 在 macOS arm64 主机上，无标准库、Core 标量和固定缓冲区严格 Arena 三种配置分别通过 x86-64 UEFI、AArch64 UEFI 和 AArch64 裸机启动。九次串口输出均包含预期的 `42`。缺少裸机宿主分配器和使用错误目标的检查均按预期失败。Linux 和 Windows 的交叉验证只检查 ELF、COFF 及指令集，没有启动对应操作系统。
