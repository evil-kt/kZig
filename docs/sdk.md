# kZig 标准库编译与 Core SDK

[Core 源码](../sdk/core/src) · [上游声明位置](../sdk/core/upstream/origins.tsv) · [实际配对](../sdk/core/upstream/contracts.tsv) · [542 项任务状态](sdk-status.csv) · [验证代码](../tests/sdk) · [最初的依赖分析](stdlib-2.5.0.md)

## 编译和查看实际绑定

在仓库根目录使用 JDK 21。普通构建输入是已随项目保存的 Kotlin 文件，无需另行检出 JetBrains 仓库。

```sh
./gradlew :tools:cli:installDist
KZIG="$PWD/tools/cli/build/install/kzig/bin/kzig"
"$KZIG" stdlib sdk/core/src -o build/my-core.klib
"$KZIG" compile examples/core --sdk=core --core-klib build/my-core.klib \
  --no-runtime --dump-sdk --dump-capabilities --emit-index --emit-header -o build/core.zig
```

[示例](../examples/core/Core.kt)导出的 `mix(40, 7)` 返回 42。旋转保留置位数，40 的二进制有两个 1，再加上 `maxOf(40, 0)`。能力报告给出 `runtime=none`，绑定报告列出上游 `maxOf`、kZig 的旋转与位计数实现以及底层指令。

`kzig stdlib` 省略目录时，CLI 用随包源码重建 Core。省略 `-o` 时只编译、回读并报告结果。加 `--dump-sdk` 后输出完整 TSV 目录。`kzig compile --dump-sdk` 列出单次应用选择的直接和间接依赖。`--emit-index` 将同一组位置写入 `sdkBindings`，`coreFingerprint` 记录本次使用的 KLIB 摘要。选中一个函数只说明它进入依赖图，不能据此判断每个动态分支是否执行。

| 配置 | 来源和边界 |
|---|---|
| `--sdk=none` | 不加载 SDK。保留标量、数组下标、基本循环和 kZig 内建。拒绝依赖标准库的顶层调用及宿主 I/O。 |
| `--sdk=core` | 加载指定或随包 Core，提供目标无关的函数。控制台、宿主时钟和进程参数需宿主支持。 |
| `--sdk=std` | 使用同一份 Core，允许现有宿主服务。支持程度以 kZig 已实现的能力为限。 |
| 省略 `--sdk` | 保留既有内建解析路径和已有构建行为。显式选择 Core 才使用新库。 |

SDK 与运行时分别选择。`--no-runtime` 要求可达代码不使用 kZig 运行时服务。`--no-gc` 仍可在 Arena 中分配。`--no-exceptions` 会拒绝含异常通道的操作。`--single-threaded` 限制共享和线程能力。原有 `--nostd` 保留其运行时裁剪语义，不能和 `--sdk=core` 或 `--sdk=std` 混用。

Gradle 插件在 `kzig { sdk.set("core") }` 中配置。若传入自建 KLIB，可设置 `coreLibrary.set(layout.projectDirectory.file("my-core.klib"))`。嵌入式编译器提供 `Compiler.compileStdlib(sourceRoot, output)`、`Profile(sdk = Sdk.CORE)`、`CompilerOptions.coreLibrary` 和 `CompilerOptions.dumpSdk`。

## 两个相互隔离的编译过程

1. [专用入口](../compiler/frontend/src/main/kotlin/org/kzig/frontend/stdlib/BuildCore.kt)把 `common/` 和 `actual/` 分成两个源码集合。只有 SDK 构建启用标准库编译、保留包、内部可见性和多平台匹配。K2 在原包名下核对 `expect` 与 `actual`。工具复用 Kotlin 2.5.0 的 Web FIR 和 KLIB 序列化，使用相同版本的 JS KLIB 提供引导符号。全过程不输出 JavaScript。
2. 在 FIR2IR 后，为库内 IR 包加上私有前缀，避免重载时和引导库的同名声明混淆。回读 KLIB 校验包、源码清单、签名、只读表和受信指令。KLIB 包含规范化的源码、完整目录、版本和内容校验值。成功后才原子替换目标文件。
3. 应用仍使用 K2/JVM 解析 Kotlin 标准 API 和 kZig 的 FIR 扩展。自定义 SDK 增加公开签名时，[签名适配](../compiler/frontend/src/main/kotlin/org/kzig/frontend/stdlib/PublicApi.kt)在单独的临时目录给 K2 提供声明。用户源码没有保留包权限。签名占位体不参与 Zig 生成。
4. [链接器](../compiler/frontend/src/main/kotlin/org/kzig/frontend/stdlib/CoreLinker.kt)只替换已解析的外部符号，使用接收者、投影、类型实参、可空性、可变参数及返回类型匹配。用户同名函数优先。无符号成员只在精确命中的调用点转给对应内部实现。普通代码不能直接调用这些内部函数。
5. 选中声明的传递依赖进入原有的布局、权限、生命周期、能力和 Zig 后端。该模式沿用现有的类型和操作内建，因此未移植的 API 仍可能在 IR 阶段报告不支持。KLIB 绑定到 Kotlin 编译器版本和 SDK 内容，应用缓存也包含 SDK 指纹。改变 `actual` 会使相关验证结果失效。

`:sdk:core:compileStdlib` 只依赖前端，产物在 `sdk/core/build/sdk/core.klib`。driver 通过运行时依赖获得包含 KLIB、来源索引和许可证的 `kzig-sdk-core` JAR。CLI、Gradle worker 和独立宿主共享它。SDK 链接在选择输出形式之前完成，源码和[直接构建](direct.md)复用相同的绑定结果。

## 当前覆盖的范围

基线为 [Kotlin 2.5.0 源码](https://github.com/JetBrains/kotlin/tree/9e595e8c8769c928d75875e38cf9daa27f10105e/libraries/stdlib)。统计按声明或函数签名区分重载。常量、属性访问器、平台契约和实际函数体各有不同分母。

| 范围 | 统计与含义 |
|---|---|
| 公共层 | 从 `commonMain` 选取 957 项原始非 expect 顶层声明，另有 10 项调整辅助函数路径或循环写法，两个从 `AbstractList.Companion` 提取的检查函数独立计算。 |
| K2 配对 | 364 项。其中 355 项来自 `commonMain`，5 项来自非 JVM 共享层，3 项来自 Native/Wasm，1 项来自 Native/WASI。 |
| 实现来源 | 227 个上游 actual 直接复用，3 个上游 actual 更改了范围检查函数的调用位置，134 个来自 [kZig 源码](../sdk/core/src/actual/kotlin)。 |
| 原目标层清单 | 542 项中配对 333 项，含 P0 的 73 项和 P1 的 260 项。另有 31 个配对属于共享层已覆盖的契约。余下 209 项中，27 项有部分编译器支持。 |
| KLIB 目录 | 1,394 个 Kotlin 函数、访问器和表读取入口，另有 67 个 Zig 数值签名、一个 UTF-16 切片签名和一个编译器映射的异常类。符号选择按需进行。 |

**Zig 调用。** [整数位操作](../sdk/core/src/actual/kotlin/Numbers.kt)、[浮点位转换](../sdk/core/src/actual/kotlin/Floating.kt)和[数学函数](../sdk/core/src/actual/kotlin/math/Machine.kt)与应用使用同一套[透明调用机制](zig-interop.md)。例如 `Int.countOneBits()` 调用 `zig.builtin.popCount(this)`，后端直接生成 `@popCount`。Core 的 `--dump-sdk` 与索引将这些底层签名标记为 `primitive`，位置指向 KLIB 内的 `zig-api/`。[字符数组转换](../sdk/core/src/actual/kotlin/text/Strings.kt)也调用普通的 [Zig 函数](../runtime/zig/utf16.zig) `zig.utf16.range`。签名扫描器从 Zig 源码读取输入、返回切片和错误通道。该函数检查范围，通用的切片返回逻辑将结果复制到当前内存域，保留未配对的 UTF-16 码元。Core 源码不再手写 `external fun`。

**数值。** 支持有符号和无符号整型的转换、位运算、比较、除余、常用数学函数与整数进制解析。浮点保留数值相等和泛型相等的区别。`UShort` 与 `Char` 同为 16 位，在字符串转换时区分数字与字符。无符号数的 C ABI 使用相应宽度的 `uintN_t`。`minOf`、`maxOf` 支持基本数值、多参数、字符串，以及具体的非泛型类所实现的 `Comparable<Self>`。自定义比较器接口仍待接入。

**数组与集合。** 八种基本类型数组和 `Array<T>` 复用上游查找、归约、映射和过滤算法。复制保留元素布局，支持同一数组的重叠范围。`Iterable` 和 `Collection` 当前使用已有列表存储，支持前向迭代和列表的双向游标。普通 `for` 保留索引循环。结构性并发修改检测、任意用户定义 Iterable、完整可变迭代器、映射和集合的实现仍有缺口。

**文本。** String 和基于 String 的 CharSequence 按 UTF-16 码元索引。支持正反向搜索、截取、替换、重复和去除首尾字符。字符映射、数字与字母分类采用上游共享表，表是静态只读数据。主机 JDK 的字符分类可能随版本变化。验证同时保存主机 JDK 与相同上游 Kotlin 代码的差异。整数与字符转换的错误类型有测试覆盖，个别平台错误消息沿用 kZig 文本。

**内存与异常。** 内联函数和回调的局部返回保留 `finally`。SDK 中由字面量和至多三个数值或字符读取组成的异常消息按值携带参数，读取消息时在当前作用域生成文本。异常越过 Arena 时不保存指向其内部的字符串。上游 `OutOfMemoryError` 类已接入内建错误编号 10，编译器核对父类和构造函数。普通用户代码的逃逸检查不变。严格模式下对外部托管内存的访问仍受限制。该机制没有把任意字符串或对象变为可跨区域传递的值。

<a id="throwables"></a>

## 异常与断言

[上游成员清单](../sdk/core/upstream/throwables.tsv)按 Kotlin 2.5.0 声明记录了 18 个异常类的 57 个构造函数和 `Throwable.message`、`Throwable.cause` 两个属性。[差分测试](../tests/sdk/exceptions.py)从这份清单生成各重载的调用，再检查消息、原因、捕获和身份。编译器直接实现的成员单独计数，不重复计入 KLIB 函数或 K2 配对。

- [断言声明](../sdk/core/src/common/nativeWasm/Assertions.kt)来自上游 Native/Wasm 共享层。[两个 actual](../sdk/core/src/actual/kotlin/Assertions.kt)在所有优化模式下启用断言。条件只求值一次，失败时才执行消息回调。回调自己抛出的异常直接传播。对照 JVM 时显式传入 `-ea`。
- `AssertionError` 属于 `Error` 分支。新增错误编号 19、20、21 分别对应断言失败、显式构造的未初始化属性访问异常和并发修改异常。编译器尚未为所有属性和迭代器自动插入对应检查。
- [原因链](../runtime/exception/cause.zig)保留原始异常的身份编号、消息、已有堆栈和上一级原因。非空链接在当前内存域分配，GC 按普通对象扫描。显式空原因不分配链接。构造器的参数按原顺序求值，`Throwable(cause)` 使用原因的字符串表示，`Throwable(message, cause)` 保留给定消息，包括空值。内建异常名称采用 Kotlin 包名。
- [未捕获异常](../tests/sdk/Uncaught.kt)逐级打印原因链和可选的抛出位置。当前只在抛出和传播时记录有界调用位置，不支持覆盖异常属性、自定义初始化逻辑和 `addSuppressed`、`suppressedExceptions`。原因链不放宽 Arena 的生命周期检查。

## 自定义 Core

[独立示例](../examples/custom-sdk)用 `kotlin.samples` 声明一组新的公开 API。`--core-klib` 选择一份完整的 Core。用示例替换随包库时，只有示例的声明及原有语言内建可用。自定义库属于受信构建输入。内容摘要可发现损坏，无法认证发布者。

```sh
"$KZIG" stdlib examples/custom-sdk/sdk -o build/sample-sdk.klib
"$KZIG" compile examples/custom-sdk/App.kt --sdk=core --core-klib build/sample-sdk.klib \
  --cache build/sample-cache --emit-header --emit-index --dump-sdk -o build/Custom.zig
zig build-obj build/Custom.zig -O ReleaseFast -femit-bin=build/custom.o
cc -Ibuild examples/custom-sdk/caller.c build/custom.o -o build/custom
build/custom
```

预期输出 `32 14`。用相同参数再次编译可观察缓存命中。自建库目前支持顶层函数、常量和只读计算属性，以及受限制的私有整型常量表。编译器还不能从任意 SDK 导入新类、运行顶层初始化器或加载用户提供的机器原语。签名适配没有实现完整的注解、契约和所有 Kotlin 类型语法。普通用户的同名重载不会被按名称替换。

## 验证和更新

```sh
./gradlew checkCoreSdk checkCorePlatforms -Pkzig.zig=/path/to/zig
./gradlew checkCorePlatforms checkIsolatedPlatforms -Pkzig.zig=/path/to/zig -Pkzig.boot=true
```

`checkCoreSdk` 需要 JDK 21、Python 3.10+、Zig 0.17.1 和 C 编译器。它重建 KLIB 并检查字节一致性，用完整签名、行列号和 KLIB 指纹核对所有测试绑定。`build/core-sdk/results.json` 包含分组统计，`coverage.tsv` 按函数列出实际选择它的测试组。数值测试对少量初等函数允许至多 4 ULP 误差。字符测试以同一份上游表在 JVM 上的执行为基准，`characters/jdk-differences.json` 单列主机差异。C 边界测试单独校验结构偏移和无符号数。另有 C++20 调用方在八种目标配置上编译，跨目标编译不代表在对应系统上运行。绑定覆盖不能代替分支、性能或并发安全证明。

`checkCorePlatforms` 在不启用 kZig 运行时的情况下链接两个 UEFI 镜像和 AArch64 裸机，开启引导选项需要[相应的模拟器与固件](platforms.md)。`checkIsolatedPlatforms` 进一步在三个目标上执行[严格 Arena](../tests/platform/sdk-core/isolated/Core.kt)中的数组、集合和 Unicode 操作，区域容量为 4 KiB，关闭 GC。它需要异常和区域分配服务。原有 `--nostd` 验证保留为独立路径。

日常构建只读 `sdk/core/src`。更新上游选取范围时，先按[审计工具说明](../tests/stdlib/README.md)准备固定版本源码和 PSI 清单，再执行以下命令。

```sh
python3 tests/stdlib/run.py --fetch --stage metadata
python3 sdk/tools/import_core.py --check
python3 sdk/tools/generate_arrays.py --check
python3 sdk/tools/generate_math.py --check
python3 sdk/tools/status.py --check
```

去掉后面四条命令的 `--check` 可以重新生成相应文件。上游源码按 PSI 声明起止位置截取，保留文档和注解，剔除未采用的 Native 专用导入。调整过的声明在 `origins.tsv` 里有独立标签。`AbstractList` 的两个检查函数改为顶层函数，内部文本搜索把一次保存区间的操作改为直接选择正向或反向循环。许可证和归属文件随[源码与索引](../sdk/core/upstream)一同分发。
