# 工程结构与编译管线

[项目首页](../README.md) · [首轮任务](../TODO.md#m0) · [原型迁移依据](prototype.md)

## 首版边界

主机端采用 Gradle Kotlin DSL、Kotlin/JVM 和单仓库多模块构建。首先固定 `kotlin-compiler-embeddable:2.5.0` 作为实验可复现的基线。使用 Gradle Wrapper 9.7.1 与 JDK 21 工具链。实验所用 JDK 版本不构成项目的最低版本要求。

目标侧的 Zig 源码、标准库、运行时和平台适配分别管理。编译器自身运行所需的 JVM、Kotlin 编译器及其依赖不会因为被主机使用而自动成为目标程序依赖。

<a id="modules"></a>

## 八个编译与命令行模块

M0 建立的六个模块已按 F01 拆出 analysis 和 lowering。下表列出直接工程依赖。Kotlin 编译器制品属于外部依赖，版本通过同一份版本目录对齐。

| 模块 | 直接工程依赖 | 职责与边界 |
|---|---|---|
| `:compiler:core` | 无 | 目标、选项、输入、诊断、源码区间和输出清单。公共数据结构不暴露 FIR、IR、Gradle、CLI 类型 |
| `:compiler:frontend` | core | 建立 K2 会话、注册 FIR 扩展、执行检查和 FIR2IR。集中处理平台配置、编译器版本差异、诊断映射及会话释放 |
| `:compiler:ir` | core | 保存一次编译内部的类型、表达式、位置和摘要模型。无 K2 依赖，不对外分发 |
| `:compiler:lowering` | ir | 在前端会话中读取 Kotlin IR，收集逻辑签名和存储要求，根据分组结果生成物理函数体 |
| `:compiler:analysis` | ir | 传播布局并按依赖分组，计算物理调用图的效果、位置与逃逸，选择能力和分配策略。可用合成输入独立测试 |
| `:compiler:backend:zig` | core、ir | 符号命名、类型映射、语句输出与源码映射。默认输出源码，可选[实验性语法树](zig-ast.md)，由外部工具消费 |
| `:sdk:core` | frontend（构建工具） | 用[独立标准库入口](sdk.md)编译公共声明和平台实现，打包 Core KLIB 与来源清单 |
| `:compiler:driver` | core、frontend、ir、lowering、analysis、backend:zig、sdk:core（运行时） | 对外提供可嵌入的编译 API，调度一次编译，拥有阶段顺序、失败处理和输出提交策略 |
| `:tools:cli` | driver，使用其公开的 core 契约 | 解析命令行、读写文件、格式化诊断、返回退出码。只有这一层可以决定退出宿主进程 |

此外有 `:tools:gradle-plugin` 和可选的 `:tools:intellij-plugin`。前者以隔离 worker 使用 driver，后者只读取带版本的构建快照。构建方法和 IDE SDK 条件见[工具说明](tooling.md)。

```text
kZig/                                 目录结构
├── compiler/
│   ├── core/
│   ├── frontend/                     K2、FIR、可选 KLIB
│   ├── ir/                           共享的编译期数据结构
│   ├── lowering/                     Kotlin IR 与 kZig 符号映射
│   ├── analysis/                     布局、摘要、寿命、能力和放置
│   ├── backend/zig/                  Zig 输出、C 头文件与控制流
│   └── driver/
├── runtime/                          memory/  gc/  exception/  stdlib/  platform/
├── tools/                            cli/  gradle-plugin/  intellij-plugin/
├── tests/testData/                   inputs/  expected/  diagnostics/
├── examples/
├── docs/
├── gradle/libs.versions.toml
├── build.gradle.kts
└── settings.gradle.kts
```

根项目只聚合构建。各模块保留自己的单元测试，共用样例放在测试数据目录。应用统一降级到结构化 Zig AST。直接构建将独立的 Runtime 模块交给 Zig 的 ZIR 缓存，查看模式可内联手写的 Runtime。独立编译器 API 与 `compile` 命令通常在 JVM 内完成。[原生 Zig 类型投影](zig-projections.md)需要编译期求值时，前端调用本机 Zig 获取目标类型信息。CLI 的[原生构建命令](direct.md)负责启动独立 Driver 和原版 Zig。

### 依赖约束

- driver 可以通过 Gradle 的 `api` 向 CLI 提供 core 契约。外部调用者只需要编译请求、结果和诊断，不传入 K2 会话或命令行参数对象。
- frontend 只负责把当前会话的产物交给下一步。通过回调或内部适配器连接 IR 阶段，保持会话在读取 IR 时有效。frontend 不依赖 driver 和 Zig 输出器。
- FIR 和 JVM 专用阶段限制在 frontend。lowering 负责 Kotlin IR 读取，driver 传入当前编译的布局和分组回调。[逻辑签名和物理实现](physical-functions.md)的交接只使用内部 IR 类型，ir、analysis 和 Zig 后端的编译类路径均不携带 K2。
- Zig 输出器读取分析结果，按已决定的存储和作用域生成目标代码。分析结果按本次编译隔离，避免连续调用泄漏状态。

<a id="pipeline"></a>

## 编译阶段与数据流

```text
.kt 源文件和源码依赖
    ↓
K2 解析 → FIR 名称与类型解析、kZig 语义扩展、诊断
    ↓
FIR2IR → Kotlin IR          ← 后续可接入匹配的本地 KLIB 缓存
    ↓
合并模块信息 → 分析 → 降级 → 计算目标程序所需的运行时能力
    ↓
应用 Zig AST → source 打印 .zig，ast 加发 .kzast，direct 仅输出 .kza
    ↓ direct 原生构建
索引树 → Zig AST → 应用 ZIR + 可复用的 Runtime ZIR → AIR → LLVM 位码 → 原生目标
```

此处的箭头表示数据流。运行时能力分析在降级前后可以反复执行，直到最终可达调用和目标依赖一致。

| 边界 | 需要保留或完成的工作 |
|---|---|
| 语法与 FIR 成员解析 | 保留上游语法。影响成员查找的规则，如 `Ref<T>.x` 自动解引用，需要在解析成员时生效 |
| FIR 解析完成后 | 校验内建注解、可写性、签名和能够静态判定的区域约束。错误要带原始文件及区间 |
| FIR2IR 交接 | 保留符号标识、取址目标、接收者、调用顺序、区域身份、异常边与源码位置。取址目标不能提前退化为临时值 |
| 全程序分析 | 汇总调用目标、引用流、逃逸、可达性、布局要求和泛型实例。递归调用图按强连通分量迭代到稳定 |
| 降级 | 选定对象布局、分配与保活方式，插入必要的借用、清理、根保护、共享访问协议和 ABI 适配 |
| 输出 | 生成可读 Zig，明确整数回绕和求值顺序。未知语义在原始源码处报错，避免输出猜测实现 |

**实际交接点**　原型采用 `JvmConfigurationPipelinePhase → JvmFrontendPipelinePhase → CheckSignatures → JvmFir2IrPipelinePhase → Emit`。正式工程也在 FIR2IR 后、JVM 专用 lowering 前接管。工程当前也借用 JVM 内建声明，目标只允许有确定降级规则的外部符号。可选 KLIB 读写路径使用另一套内建声明，经过对照验证才复用。

## 编译器 API 与 CLI

以下为[公共接口](../compiler/core/src/main/kotlin/org/kzig/core/Compiler.kt)的简化示意。

```kotlin
data class CompilationRequest(
    val sources: List<SourceInput>,
    val options: CompilerOptions
)

data class CompilationResult(
    val diagnostics: List<Diagnostic>,
    val outputs: List<GeneratedFile>
)

interface KZigCompiler {
    fun compile(request: CompilationRequest): CompilationResult
}
```

请求携带源码标识、内容和选项。结果中的生成文件有相对输出路径、内容和可选映射。诊断携带来源阶段、严重性、消息、文件、行列和可选的关联位置。库调用可以在同一进程内连续执行，不调用 `exitProcess`，不要求工作目录固定。

| 目标用法 | 预期行为 |
|---|---|
| `kzig compile Sample.kt -o build/sample.zig` | M0 单文件生成。成功返回 0，失败返回非零并将诊断送往标准错误 |
| `kzig compile Sample.kt --zig-backend=ast -o build/sample.zig` | 构造语法树，发布源码和同名 .kzast，可用安装包中的适配器验证 |
| `kzig build-obj Sample.kt -o build/sample.o` | 直接构造索引树，经独立 Driver 和 LLVM 位码生成对象文件，临时中间文件在退出时清理 |
| `kzig compile Sample.kt --dump-fir` | 输出 FIR 调试信息，区分解析错误与后端错误 |
| `kzig compile Sample.kt --dump-ir` | 输出交接点的 Kotlin IR，便于复核符号和调用 |
| `kzig compile src/ -o build/zig/` | M1 目录输入，文件顺序和命名可复现，诊断保留原模块与文件 |

失败时不提交任何本轮不完整的产物，不截断已有有效文件。已有文件的覆盖策略由 CLI 明示。调试转储与正常源码分离，测试应归一化机器相关的绝对路径。

## 从实验迁移

| 实验中的实现 | 正式归属 | 第一处要补的测试 |
|---|---|---|
| `main` 与命令行参数 | tools:cli | 参数错误、输出目录和退出码 |
| `Driver` 的流程拼装 | compiler:driver | 同一进程按成功、失败、成功顺序编译 |
| JVM 阶段选择与 `CheckSignatures` | compiler:frontend | 保留 K2 诊断，区分类型错误与目标不支持 |
| `Emit.expr` 里的调用识别和数值语义 | compiler:lowering | 根据已解析符号匹配操作，拒绝同名伪内建函数 |
| `Emit.emitFile` 和写出逻辑 | compiler:backend:zig 与 CLI | 输出逐字比对，保留源位置，不写样例的 JVM 字节码 |

<a id="cache"></a>

## 源码分发与 KLIB 缓存

当前实现见[缓存记录](progress.md#m1)。早期库以源码分发。多模块联合分析仍保留模块命名空间、依赖边界和可见性。同一源码包可以参与多个最终程序的编译。

1. 先建立不使用缓存的正确性基线。导入匹配缓存时仍要向前端提供声明和符号元数据。
2. 验证现有 KLIB 机制能否往返保存 IR、函数体、泛型、注解、kZig 扩展信息和相对源码位置。JVM 前端原型没有验证该能力。
3. 缓存键覆盖源内容、依赖内容或有效签名与内联体、Kotlin 和 kZig 版本、内建声明、前端选项及影响语义的目标配置。缓存丢失、损坏或版本不符时回到源码。
4. 每个最终程序重新传播 CStruct 约束，计算专用布局、特化、逃逸、根和运行时需求。缓存不得跨程序复用已经固化的字段偏移。
5. 使用冷构建、命中、失效和删除缓存四种路径比对同一输入。更换上游版本时先跑前端契约和输出回归。

公开 MIR 格式和独立 LIR 暂缓。[实验性 Zig AST](zig-ast.md)接在物理函数之后，两种后端复用同一份 KLIB，并分别校验最终输出。

## 长期拆分

编译管线的[独立分析测试](../compiler/analysis/src/test/kotlin/org/kzig/analysis/ProgramAnalysisTest.kt)覆盖类型位置、递归和随机布局。后续工具应依赖 driver 公开的协议，避免依赖共享 IR 的临时实现。Gradle 和 IDE 工具通过编译器库接入，不调用 CLI 子进程。目标侧按[运行时能力与平台](runtime.md)逐步添加，避免主机编译器依赖目标程序的分配器或 GC。
