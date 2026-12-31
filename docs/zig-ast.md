# 实验性 Zig AST 后端

[编译管线](architecture.md) · [实施清单](../TODO.md) · [物理函数](physical-functions.md)

本页介绍当前查看模式，并保留第一版的基准数据。直接生成对象、库、位码或可执行文件请见[免源码输出的原生构建](direct.md)。

默认后端继续输出 Zig 源码。`--zig-backend=ast` 从已经完成布局、整函数分组和可选部分特化的 `PhysicalFunction` 构造语法树，输出可编译的 `.zig` 和可独立读取的 `.kzast`。两份文件都由同一次树遍历生成。安装包包含适配 Zig 0.17.1 的主机工具源码。

## 试用

在项目根目录执行以下命令。`zig` 需要指向 0.17.1。

```sh
./gradlew :tools:cli:installDist
KZIG_HOME=tools/cli/build/install/kzig
"$KZIG_HOME/bin/kzig" compile tests/testData/inputs/Flow.kt \
  --zig-backend=ast --emit-header -o build/flow.zig
zig build-exe "$KZIG_HOME/share/kzig/ast/AstBridge.zig" -femit-bin=build/ast-bridge
build/ast-bridge build/flow.kzast --verify > build/flow.rendered.zig
zig build-obj build/flow.rendered.zig -O ReleaseFast -femit-bin=build/flow.o
```

`--zig-backend=source` 显式选择原路径。AST 模式有两个输出，命令行需提供 `-o`。`--next` 开始的每个作业重新选择后端。编译库通过 `CompilerOptions(zigBackend = ZigBackend.AST)` 开启。生成失败仍按同一组文件处理。两条路径共用 KLIB 输入缓存，各自保存输出校验记录。

## 数据流

1. [模块输出器](../compiler/backend/zig/src/main/kotlin/org/kzig/zig/ZigEmitter.kt)共用目标检查、运行时选择、记录定义、ABI、GC 帧和位置表。每个物理函数和投影方法只降级一次。
2. [函数体降级](../compiler/backend/zig/src/main/kotlin/org/kzig/zig/AstBody.kt)将所有应用语义写成节点，包含复杂引用、异常、Arena、并发与动态派发。原先的文本片段和占位声明拼接逻辑已删除。
3. [遍历器](../compiler/backend/zig/src/main/kotlin/org/kzig/zig/ZigTokens.kt)从同一棵树生成可读文本及后序节点记录。`.kzast` 的偏移按 UTF-8 字节计。末尾根节点标出应用部分的起点，之前的独立 Zig Runtime 是查看模式为单文件编译保留的前缀。
4. [适配器](../compiler/backend/zig/src/main/zig/AstBridge.zig)只在查看模式下解析内联 Runtime 前缀。直接构建使用带独立 Runtime 模块的 `.kza`，不在树内放入 Runtime 源码。
5. 适配器调用 `AstGen.generate` 并检查错误，标准输出为 `Ast.renderAlloc` 的结果。`--verify` 另行解析完整缓冲区，比较两棵树的标准化渲染、ZIR 指令种类序列和字符串表。节点编号及位置数据随构造顺序变化，因此不对整份 ZIR 作字节相等承诺。类型检查、链接与实际执行由后续 Zig 和 C 工具完成。

## 验收

```sh
./gradlew check checkDistribution
./gradlew checkZigAst -Pkzig.zig=/path/to/zig
```

[原生对照](../tests/native/zig_tree.py)分别调用两个后端，比较 `.zig`、C 头文件、请求的索引以及树内的 UTF-8 源码。随后只对适配器渲染结果运行原生用例和跨目标构建。[主机测试](../compiler/driver/src/test/kotlin/org/kzig/driver/ZigAstTest.kt)还逐项检查诊断、源码映射、分析输出、缓存和 Unicode 偏移。

`build/native-ast/trees.json` 记录节点事件数 `direct`、内联 Runtime 的词元数 `runtime_tokens`、总词元数 `tokens` 和 ZIR 长度 `zir`。直接应用树的 `runtime_tokens` 必须为零。

[附加语料](../tests/native/ast_corpus.py)复用泛型基准、随机算术、SDK 内存模式和数值测试。先用相同的 Zig 和 JDK 生成 JVM 及原生参考输出。已有本轮参考数据时可单独运行脚本。

```sh
export ZIG=/path/to/zig
./gradlew checkCoreSdk checkDifferential
python3 tests/native/ast_corpus.py
```

脚本在 `build/ast-corpus` 单独生成程序。随机输入、三种内存模式以及集合、数组、文本等对照 JVM 输出。数学与无符号测试对照原 SDK 测试已验证的同模式原生输出，避免将浮点容差误报为后端差异。字符测试复用同一平台的参考程序，C 布局和边界条件使用独立调用方。

原生回归在 Debug 和 ReleaseFast 各执行 53 项，另有 31 项 Zig 运行时测试。部分特化用例每种模式均检查 2,051 组输入和副作用顺序。跨目标检查生成 x86-64 UEFI 的 COFF 和 AArch64 裸机的 ELF 对象文件，未执行固件启动。

## 2026-12-29 第一版统计与基准（历史记录）

[旧版逐程序计数](measurements/zig-ast-20261229.csv)保留了模板和片段的统计。以下命令可以汇总当前输出，并用[原有 14 个泛型工作负载](../tests/bench/physical.py)测量 Kotlin 端开销。

```sh
python3 tests/native/zig_tree.py > build/zig-ast.csv
python3 tests/bench/zig_ast.py
```

每份源码中的函数声明和原型按 UTF-8 字节计数。函数内的类型、表达式和语句模板均为不重叠的叶子，可按 `fragment_bytes / declaration_bytes` 估计模板占比。程序外壳与运行时源码另计入完整的 Token 统计。各程序重复携带的运行时按每次编译实际处理的次数计算。

2026-12-29 UTC 在 macOS arm64、Zig 0.17.1 上，69 个原生测试输入与 32 个附加输入的源码和树内缓冲区均逐字一致，适配器通过渲染与 AstGen 对照。

| 观察范围 | 结果 |
|---|---|
| 整个程序 | 5 / 101 跳过 Parser，包括双向 C 调用、跨模块和无运行时 Core |
| 物理函数及原型 | 4,309 个声明，22 个程序在声明内部无需导入任何片段 |
| 解析器处理的 Token | 1,860,784 / 2,321,589，约 80.2% |
| 函数中由模板给出的文本 | 3,485,223 / 5,547,950 字节，约 62.8% |
| 全部文件体积 | `.zig` 共 10,635,095 字节，附加 `.kzast` 共 17,087,700 字节，后者含完整文本缓冲区 |

`Flow` 和 `Scalars` 的函数内部模板数均为零。前者的 1,291 个 Token 中还有 407 个来自外层声明。复杂用例中，一个 Arena、异常处理或容器模板可能带入嵌套运算，因此片段数与解析工作量需要分开观察。

[编译基准](../tests/bench/ZigAstBench.java)使用同一 JVM 和 640 MiB 堆上限，固定开启部分特化，每轮打乱程序顺序并交替两种后端的先后次序。预热 8 轮后测量 12 轮。每对编译都检查源码和头文件。计时包括 K2、分析、输出和文件发布，排除 JVM 启动、Zig 适配器和原生工具链。线程累计分配量无法表示进程峰值内存。原始样本和汇总写入 `build/zig-ast-bench`。

本次使用 GraalVM CE JDK 21.0.2，记录了[全部 560 次编译](measurements/zig-ast-pairs-20261229.csv)，包括预热。每轮分别累加两个后端各 14 个程序的指标，再计算当轮 AST 相对源码的变化率。[分项汇总](measurements/zig-ast-compile-20261229.csv)的 `all` 行对 12 个变化率取中位数和四分位数。独立计算的两个耗时中位数不能直接相除来复现配对结果。

| 指标 | 配对中位变化 | 中间 50% 的范围 |
|---|---:|---:|
| CLI 耗时 | +1.67% | −6.03% 到 +8.00% |
| 编译线程 CPU 时间 | −0.21% | −2.30% 到 +1.72% |
| 编译线程累计分配量 | +0.83% | +0.81% 到 +0.84% |

12 轮的分配量都略有增加，每 14 个程序的配对差值中位数为 10.4 MiB。耗时有 7 轮增加、5 轮下降。保留源码默认值，后续比较应计入外部适配器和目标文件生成。

## 边界

- `.kzast` 仅供同一版本的受信任构建流程使用。升级 Zig 必须复核节点布局、Token 重定位、AstGen 和渲染差分。程序 ABI、KLIB 与库分发协议保持原有边界。
- 第一版 `--zig-backend=ast` 的对照路径保留源码缓冲区，使用渲染结果编译原生样例。后续 `direct` 路径将索引树交给适配器生成位码，单独验证编译与执行。以上编译时间仅适用于第一版。
- 旧数据中的 `fragments` 和 `template_tokens` 仅描述历史实现。当前[直接构建](direct.md)另行验证应用节点、Runtime 模块和缓存行为。
