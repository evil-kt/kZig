# 独立 Compiler Driver

[原生构建](direct.md) · [驱动入口](../tools/native/driver/Driver.zig) · [注入检查](../tests/native/driver_injection.py)

所有原生构建命令都使用 `kzig-driver`。它从未修改的 Zig 0.17.1 源码构建，读取 `.kza`，直接提供应用 AST 和 ZIR，复用 Zig 的语义分析、AIR 和位码生成。原版 Zig 继续负责机器码与链接。

## 使用

在仓库根目录使用 JDK 21、Python 3.12 或更高版本和原版 Zig 0.17.1。

```sh
export ZIG=/path/to/zig
./gradlew :tools:cli:installDist
KZIG_HOME="$PWD/tools/cli/build/install/kzig"
python3 "$KZIG_HOME/share/kzig/ast/prepare.py"
"$KZIG_HOME/bin/kzig" build-exe examples/hello -O ReleaseFast -o build/hello-driver
build/hello-driver
```

准备脚本支持 `--archive /path/to/zig-0.17.1.tar.xz` 离线构建。CLI 默认从 `KZIG_TOOLCHAIN_HOME` 下的 `toolchains/kzig-0.17.1` 查找 Driver，未设置时使用当前目录的 `.kzig`。可以通过 `KZIG_DRIVER` 指定可执行文件路径。若缺少 Driver，构建直接报错并保留原有输出。

## 接入点

1. [准备脚本](../tools/native/prepare.py)先核对官方归档 SHA-256，将完整源码解压到临时子目录。Driver 位于子目录外，使用自己的[宿主编译选项](../tools/native/driver/options.zig)。构建前后分别对上游文件路径及内容计算摘要，结果写入工具链目录的 `driver-source.json`。发现差异会终止安装。
2. Driver 解析 kZig 需要的目标、优化、链接和模块选项，创建 `Compilation.Config`、根 `Module` 和可选的 Runtime 依赖。`Compilation.create` 会填充 `Zcu.module_roots`。
3. 通过根模块索引取得尚未加载的 `Zcu.File`。复用[索引树解码器](../compiler/backend/zig/src/main/zig/AstBridge.zig)和[输入适配](../compiler/backend/zig/src/main/zig/CompilerInput.zig)，调用 `AstGen.generate`，写入文件的词元缓冲区、AST、ZIR、状态和真实输入的文件元数据。
4. 上游按扩展名识别模块，并在 `Compilation.update` 中复查文件元数据。Driver 将 `app.kza` 登记为逻辑文件 `app.zig`，仅在本次编译的 I/O 接口中把该路径的只读打开操作映射到真实 `.kza`。其余操作交给原有的 `Io.Threaded`。没有创建占位文件，也没有改写应用 ZIR 缓存。若输入变化或更新后原 AST、ZIR 被替换，构建会报错。
5. 编译完成后，Driver 通过 `Compilation.getAllErrorsAlloc` 收集错误，向用户显示真实输入路径。成功时交出 LLVM 位码。[CLI](../tools/cli/src/main/kotlin/org/kzig/cli/NativeBuild.kt)调用原版 Zig 完成机器码生成和链接。
6. Driver 设置 `skip_linker_dependencies`，避免在位码阶段生成 MinGW 导入库。LLVM 位码没有携带 Zig 语义分析收集的 Windows 导入库列表。无 libc 的 Windows 控制台程序由 CLI 在最终链接阶段指定控制台子系统、`kernel32` 和 `ntdll`。MinGW 由 Zig 按名解析。在非 Windows 主机上使用显式 x86_64 或 AArch64 架构交叉编译 MSVC 或自动 ABI 时，CLI 用 `zig cc` 预处理 Zig 随附的 DLL 定义，再由 `zig dlltool` 在临时目录生成导入库。此流程不提供完整的 MSVC C 运行库。对象、静态库和 UEFI 构建不添加这些链接选项。

## 验证

```sh
./gradlew checkZigDirect checkZigDirectGcStress -Pkzig.zig="$ZIG"
```

`checkZigDirect` 包含 CLI、Runtime 缓存和 `checkDriverInjection`。注入测试检查上游摘要、默认安装路径、缺失 Driver、同名文件隔离、无效节点、目标诊断与失败时保留旧输出。`verifyKZig` 还会比对 Driver 与源码路径在常规和 GC 压力模式下的覆盖范围。附加语料、应用树与 ZIR 对照及固件启动见[原生构建验证](direct.md)。

## 切换前的差分记录

以下数据来自 2026-12-30 移除旧方案之前的对照实验。旧编译器及其构建和测试脚本已移除，历史数据仅用于说明当时的决策。

在 macOS arm64 上使用 Zig 0.17.1。构建前后，上游 21,962 个文件的路径和内容摘要完全相同，见[源码校验记录](measurements/driver-source-20261230.json)。在只安装独立 Driver 和原版 Zig 的工具链目录中，CLI 也能从 Kotlin 构建并运行 Hello。故意放置同名且语法错误的应用 `.zig` 文件不影响构建，原文件保持不变。

### 编译与执行

- 两条路径分别生成了 69 份原生测试和 32 份附加语料的应用树。全部 101 份树、101 份 C 头文件、19 份索引逐字节一致。
- [逐程序差分](measurements/driver-diff-20261230.csv)使用同一份 `.kza` 分别编译。每个程序的对象文件可执行段逐字节一致，合计每条路径 8,185,030 字节。所有全局符号清单一致。宿主目标使用 ReleaseFast，两个跨目标样例使用 ReleaseSmall。
- LLVM IR 只统一 `!DIFile` 中的应用文件扩展名和 `builtin.zig` 缓存目录标识，101 组全部一致。每组的位码大小相同，对象文件大小也相同。直接比较完整文件时，只有 `bare` 和 `uefi` 两组位码及对象文件完全一致，不能据此承诺所有产物逐字节可复现。
- Debug 和 ReleaseFast 各通过 53 项原生检查，执行报告相同。两种优化模式下的 36 份 SDK 输出一致。另通过了 14 组泛型负载、10 组 JVM 对照和 Runtime ZIR 缓存恢复测试。
- 在 `--nostd`、Core 无 Runtime 和 Core 固定缓冲区隔离配置下，x86_64 UEFI、AArch64 UEFI 和 AArch64 裸机共 9 次 QEMU 启动均返回预期值 42。

完整对象差分运行后，Driver 调整了错误路径显示和退出码。用最终安装包重新对照了全部 101 组归一化 LLVM IR 和位码大小，另对 `sample`、`flow`、`hello`、`uefi`、`bare` 重跑对象差分，结果均与记录相符。

### 编译成本

[配对样本](measurements/driver-timings-20261230.csv)包含 1 轮预热和 6 轮测量。每轮随机排列 14 个泛型程序，交替决定同一输入先跑哪条路径。两端均为 Debug 构建的编译器，应用使用 ReleaseFast。从启动进程计时到写出位码并退出，包含输入输出和 Runtime 缓存命中，不含 Kotlin 编译、位码转机器码和链接。

每轮分别累计 14 个进程的耗时及 CPU 时间，取该轮最高的单进程峰值 RSS。下表分别报告两列各自的中位数及每轮相对变化的中位数。

| 指标 | 旧编译器 | 独立 Driver | 配对变化 |
| --- | ---: | ---: | ---: |
| 总耗时 | 7.010 s | 7.119 s | +2.14% |
| CPU 时间 | 7.844 s | 7.852 s | +0.27% |
| 峰值 RSS | 102.23 MiB | 100.03 MiB | −2.42% |

六轮耗时增幅在 0.47% 到 5.85% 之间。这次实验支持去掉上游补丁，尚未看到编译加速。两条路径的宿主线程数和分配器配置也会影响结果。升级 Zig 时需要重新验证编译结果。

## 边界

- 原版 `zig build-obj` 仍然不识别 `.kza`。需要单独构建 Driver 并提供同版 Zig 的库和工具。应用树仍然是受信任的内部构建产物。
- 独立 Driver 根据编译后 Runtime 文件是否仍持有 AST 来判断 ZIR 命中。错误诊断可能让 Zig 重新加载 AST，此时统计无法区分首次解析和诊断重解析。差分和计时只使用成功编译的输入。
- 版本升级要复核 `Compilation.create`、`Zcu.File` 的所有权和状态、文件变更判断、`Io.Threaded` 的数据布局、Runtime 缓存标识与位码出口。当前只覆盖 kZig 使用的单次 AOT 请求，未验证增量更新和长期驻留进程。
- 调试元数据保留逻辑文件名，调试器可能将它显示为 `.zig`。诊断输出单独映射回 `.kza`。如果要精确映射 Kotlin 源码，仍需继续处理调试信息。
