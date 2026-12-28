# Kotlin 2.5.0 标准库能为 kZig 复用多少代码

[逐项 actual 清单](stdlib-2.5.0/actual-required.csv) · [四层 expect 对照](stdlib-2.5.0/expect-all.csv) · [类型成员](stdlib-2.5.0/expect-members.csv) · [分包统计](stdlib-2.5.0/packages.csv) · [原生实测函数](stdlib-2.5.0/verified.csv) · [复跑方法](../tests/stdlib/README.md)

> 本文记录专用编译模式落地前的基线实验。当前实现见 [Core SDK](sdk.md) 和[逐项移植状态](sdk-status.csv)。下面的原始计数保留作对照。

**建议将上游公共源码作为 Core 的主要来源，先实现标准库专用编译入口，再按依赖引入成组的 Kotlin 函数。** 在 Kotlin 2.5.0 的 5,252 个公共顶层声明中，4,535 个已有定义，占 86.35%。这是候选清单。在独立的 kZig 实验编译器中，已把 267 个上游函数按原包名、原函数体一起编译、链接并执行，与 JVM 对照 4,272 组结果全部一致。样本主要来自数组，不能将样本比例外推到整个标准库。

对完整 API 做预算时，仅采用公共层需要满足 681 个顶层契约。继续引入非 JVM、Native/Wasm、Native/WASI 三层共享源码后，**目标层还需满足 542 个顶层契约**。其中 389 项可参考 Kotlin/Native 的 Kotlin 函数体或访问器。已有 kZig 内建支持的项目也计在契约里，接入时可以通过编译器映射或适配器满足。

## 1. 分母与版本

基线为 [JetBrains/kotlin v2.5.0 的标准库目录](https://github.com/JetBrains/kotlin/tree/9e595e8c8769c928d75875e38cf9daa27f10105e/libraries/stdlib)，提交为 `9e595e8c8769c928d75875e38cf9daa27f10105e`。另取得 [Maven Central 的 2.5.0 发行物](https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.5.0/)，用 Gradle 模块元数据核对 SHA-256。解析用 JDK 21、Kotlin 2.5.0，原生实验用 Zig 0.17.1、macOS AArch64。

[上游源码集配置](https://github.com/JetBrains/kotlin/blob/9e595e8c8769c928d75875e38cf9daa27f10105e/libraries/stdlib/build.gradle.kts#L419)将三个目录合并为 `commonMain`。其中 `common/src` 34 个文件，`src` 167 个文件，`unsigned/src` 16 个文件。按三个目录合计，216 个文件与标签源码逐字节相等，仅 `KotlinVersion.kt` 的生成版本值从 2.5.255 变为发行值 2.5.0。统计基于发行值。JVM 源码包中的公共文件与公共源码包完全相同，只计一次。Web 专属的 14 个文件和独立的 `kotlin.test` 不纳入 kZig 路线。

| commonMain 的组成 | 顶层声明数 | 含义 |
|---|---:|---|
| 有实现的函数 | 4,188 | 含泛型、inline、生成重载及私有辅助函数 |
| 有初始化或访问器的属性 | 93 | 仍需支持属性降级和依赖 |
| 类型和别名 | 254 | 包含 114 个类、76 个注解、39 个接口、15 个对象、8 个枚举和 2 个类型别名 |
| 必需 expect | 681 | 561 个函数、16 个属性、104 个类型。603 项 public、78 项 internal |
| 可选 expect | 36 | 全部为标有 OptionalExpectation 的注解 |
| 合计 | **5,252** | 包含所有可见性、弃用和隐藏声明 |

一个重载计一项。类的构造器、属性和方法在成员表中单列，不与顶层契约相加。4,535 项非 expect 中有 4,193 项 public、155 项 internal、187 项 private。public 修饰符并不保证当前语言版本仍可调用。217 个文件中有 130 个完全没有 expect，35 个混合文件，52 个只有 expect。

统计使用 Kotlin PSI。对照发行 KLIB 的包、名称、声明种类、expect 标志与重载数量，逐组无差异。四层源码还分别用 Kotlin 元数据编译器和逐层的 refines 路径编译通过，验证了源码对应关系。元数据通过只保证能完成该阶段的编译。

## 2. 哪些 actual 可以沿用上游

按照 [Kotlin 的 expect/actual 规则](https://kotlinlang.org/docs/multiplatform/multiplatform-expect-actual.html)，目标可以提供实际声明或由合适的类型别名满足契约。[OptionalExpectation](https://kotlinlang.org/api/core/kotlin-stdlib/kotlin/-optional-expectation/) 允许目标省略对应的预期注解。是否需要保留该注解表达的 kZig 语义要另外审查。

[逐项方案对照表](stdlib-2.5.0/scenarios.csv)中每列代表采用到该层为止的全部源码。将目标列筛选为“待满足”，即可取得对应方案的契约清单。

| 逐层采用 | 文件数 | 新增必需 | 满足先前必需 | 新增可选 | 尚需覆盖 |
|---|---:|---:|---:|---:|---:|
| commonMain | 217 | 681 | 0 | 36 | **681** |
| commonNonJvmMain | 18 | 7 | 51 | 0 | **637** |
| nativeWasmMain | 108 | 26 | 109 | 1 | **554** |
| nativeWasmWasiMain | 1 | 3 | 15 | 0 | **542** |

第二层提供异常体系、部分字符分类和 Unicode 代码点操作，新增 6 个字符表辅助函数与反射的 `findAssociatedObject`。第三层补掉这 6 项并满足 103 项原始公共契约。它还实现了一个原有可选注解，并新引入一个可选注解。第四层有 `StringBuilder` 及 14 个相关顶层函数，新增 3 个字符串构造和插入原语。

最终 542 项由原始 commonMain 剩下的 **512 项**和中间层新增后仍未满足的 **30 项**组成。跨四层共有 754 个 expect，其中 717 个必需，175 个已有共享实现，37 个可选。这里的 717 与单独 commonMain 的 expect 总数碰巧相同。

- [非 JVM 共享层](https://github.com/JetBrains/kotlin/tree/9e595e8c8769c928d75875e38cf9daa27f10105e/libraries/stdlib/common-non-jvm/src)优先接入字符和异常实现。异常成员依赖 kZig 的 Throwable、消息存储和清理协议。
- [Native/Wasm 集合](https://github.com/JetBrains/kotlin/tree/9e595e8c8769c928d75875e38cf9daa27f10105e/libraries/stdlib/native-wasm/src/kotlin/collections)已提供 List、MutableList、ArrayList、Map、HashMap 等实际声明。先对接数组存储、清除引用槽及迭代协议，再决定哪些专用 lowering 可以逐步缩减。
- [Native/Wasm 文本](https://github.com/JetBrains/kotlin/tree/9e595e8c8769c928d75875e38cf9daa27f10105e/libraries/stdlib/native-wasm/src/kotlin/text)包含 Regex 和 Unicode 支持。引入整个目录会同时带入规范分解、浮点格式化、BitSet 等依赖。
- [Native/WASI 的 StringBuilder](https://github.com/JetBrains/kotlin/blob/9e595e8c8769c928d75875e38cf9daa27f10105e/libraries/stdlib/native-wasm/wasi/kotlin/text/StringBuilder.kt)可单独评估。检查 `unsafeStringFromCharArray` 的复制、别名及内存归属，防止结果保留已离开区域的字符缓冲区。

以上采用的是固定源码集组合。按功能裁剪 Core、只移植某些文件或绕开上游内部辅助接口时，应重新计算依赖。kZig 可以继续作为独立语言，利用这些声明定义目标边界，无需承诺 KMP 二进制兼容性。

## 3. 剩下的 542 项怎么做

逐项表的 ID 区分重载。匹配键包括包、声明种类、名称、接收者、类型参数个数、参数类型和 vararg，类型参数按位置归一化。额外核对函数和属性的返回类型，省略的 Unit 归为同一类型。预期类型可以对应实际类型别名。对照 [Native 实现目录](https://github.com/JetBrains/kotlin/tree/9e595e8c8769c928d75875e38cf9daa27f10105e/kotlin-native/runtime/src/main/kotlin)时，542 项都找到了唯一的顶层参考。此步是源码签名比对，没有把 Kotlin/Native 运行库链接进 kZig。

| Native 端参考形式 | 项数 | 对 kZig 的工作 |
|---|---:|---|
| Kotlin 函数体或属性访问器 | 389 | 380 个函数和 9 个属性。优先复用算法，逐项审查内部依赖、分配、GC 和错误路径 |
| 顶层 external 函数 | 92 | 90 个带 GCUnsafeCall，2 个带 TypedIntrinsic。其中 61 个属于 kotlin.math。重新绑定或实现等价语义 |
| 类型或类型别名 | 61 | 39 个预期类、18 个接口、2 个对象、1 个枚举和 1 个注解。检查对象布局、成员及内建操作 |

其中 471 项公开，71 项内部。61 个预期类型共有 637 个显式成员和构造等子声明，包含 501 个函数。对应 Native 类型内部还发现 142 个 external 成员。两侧的成员数量不要求相同，实际类型可能有额外实现细节。另有 203 个顶层参考来自 Native 的 generated 目录，主要是数组重载和 `minOf` / `maxOf`。这些计数相互交叉，不能相加作为任务总数。

[按任务组拆分](stdlib-2.5.0/groups.csv)给出一个实施建议。下面按源码包归类，包含中间层新增契约。

| 需要适配的包或领域 | 项数 | 代表接口 |
|---|---:|---|
| kotlin.collections | 165 | 160 个公共层遗留项，另有数组初始化、清除、替换等 5 个内部辅助接口 |
| kotlin | 103 | Any、Int、Array、String、Throwable、enum、unsigned、lazy |
| kotlin.math | 77 | 超越函数、舍入、极值、位级浮点操作 |
| kotlin.text | 74 | UTF-16、编码、查找、格式化、大小写、StringBuilder 底层操作 |
| kotlin.comparisons | 42 | minOf、maxOf 重载 |
| kotlin.concurrent.atomics | 25 | 标量与数组原子操作、引用更新 |
| kotlin.reflect | 14 | KClass、KCallable、KProperty、关联对象 |
| kotlin.time | 10 | 时钟、DurationUnit、换算与序列化 |
| kotlin.coroutines 及 intrinsics | 7 | SafeContinuation、启动、拦截与恢复 |
| kotlin.internal.dtoa | 7 | 浮点格式化的数组读写与复制 |
| kotlin.io | 6 | print、println、readln、readlnOrNull 以及 Serializable |
| kotlin.text.regex | 4 | Unicode 规范分解 |
| 其余包 | 8 | 默认随机源、UUID、枚举元数据、一次性序列和 Native 辅助类型 |
| **合计** | **542** | |

### 建议的首批工作

1. **打通 SDK 编译入口。** 当前[前端](../compiler/frontend/src/main/kotlin/org/kzig/frontend/K2Frontend.kt)让普通程序通过 JVM 版标准库解析 Kotlin 符号。为可信的 SDK 源码单独建立 source set、符号归属与内部可见性，避免同时解析 JVM actual 和目标 actual。用户模块保持原有保留包限制。
2. **优先补齐最常用的契约。** 在 4,281 个公共实现中，FIR 直接符号引用涉及 Int 的有 1,460 个，Iterator 有 577 个，ArrayList 有 382 个，NoSuchElementException 有 362 个。先处理数值、数组、字符串、异常和迭代协议。利用现有 [数组运行时](../runtime/stdlib/sequence.zig) 与 [字符串运行时](../runtime/stdlib/string.zig)，逐步对接上游实际声明。
3. **分配继承当前作用域。** 数组扩容、字符串复制及隐式装箱应继续遵守 kZig 的生命周期规则。按需引入方差、泛型与回调支持，避免丢失只读约束。尤其要复核 Kotlin data class 对象身份假设与 kZig 默认值复制之间的差异。
4. **宿主能力按需接入。** 对控制台、系统时间、默认随机源等单独提供服务。反射、协程和涉及托管引用的原子操作可以另行排期。任务表的 P0 113 项、P1 360 项、P2 58 项及宿主 11 项是建议顺序，不代表最小闭包，也不表示已经写好了这些 actual。

### 为什么要一起移植

在 [公共数组源码](https://github.com/JetBrains/kotlin/blob/9e595e8c8769c928d75875e38cf9daa27f10105e/libraries/stdlib/common/src/generated/_Arrays.kt#L12915)中，`IntArray.map` 依赖 `mapTo`，`IntArray.filter` 依赖 `filterTo`。只加入外层函数时，实验编译器报告未知的 transform 或 predicate。连同相应辅助函数一起引入，原始函数体即可工作。这是高层 API 能复用、底层接口仍需对齐的具体例子。

4,281 个带实现的顶层函数和属性中，3,355 个来自 commonMain/generated。忽略注解和单独的类型引用时，3,409 个直接引用必需契约，4,237 个通过一条或多条符号边可以到达必需契约。加入类型引用后，4,281 个都能到达某项必需契约。这里将成员折叠到所属顶层类型，按来源声明去重。合成调用、函数类型 invoke 和少数无法映射的符号另列。这个图用于排优先级，不能据此断言运行时一定会调用某个服务。

## 4. kZig 实际执行到了哪一步

### 文件级和声明级

| 实验 | 结果 | 如何理解 |
|---|---:|---|
| 正式编译器原样输入 commonMain 单文件 | 0 / 217 | 217 个都收到 K2 的 Kotlin 包保留诊断。其中 87 个也涉及多平台机制，135 个也有内部可见性问题，三项可重叠 |
| 仅在独立测试前端放开 Kotlin 包名 | 1 / 217 | 只有 internal/Annotations.kt 产生 Zig，主要是一个枚举 |
| 再启用标准库编译、friend 可见性及相关 opt-in | 10 / 217 | 100 个文件在 K2 被阻断，107 个在 IR 被阻断。通过文件也可能只生成部分类型或非泛型成员 |
| 同一实验配置下按单个非 expect 顶层声明探测 | 264 / 4,535 | 256 个函数和 8 个类型生成原生目标文件。额外导出函数地址或类型大小以强制 Zig 分析 |
| 只做单声明探测时没有独立入口 | 2,520 | 泛型、内联模板、注解等缺少独立入口，不能直接判为不可移植 |
| 其余独立声明 | 1,751 | 225 项 K2 诊断、1,526 项 IR 诊断。相邻依赖缺失也会触发失败 |

直接把整个 commonMain 当普通 JVM 输入投给当前 kZig 驱动，还在 ReversedViews.kt 遇到 K2 文件归属异常。上游公共元数据编译通过。应单独设计 SDK 编译模式，不应全局允许业务代码向 Kotlin 保留包注入声明。上述实验将改动限制在构建目录，通过独立 JVM 类路径加载。实验在解析时仍借用 JVM 标准库符号，未证明可以摆脱 JVM 声明完成自举。

### 调用方验证

初始抽取 357 个候选重载。FloatArray 和 DoubleArray 的 contains、indexOf 四项带有 `hiddenSince = "1.7"`，2.5.0 JVM 端无法用普通 Kotlin 源码调用。剩余 353 个来自 10 个以数组、集合和数值操作为主的文件。样本选择依据是能否构造具体输入和明确的整型观测结果。

- 第一轮，175 个单声明用例实际执行了上游函数体，82 个输出符合预期但没有进入标记函数体，95 个未通过 kZig，1 个生成 Zig 后未通过目标编译。
- 从失败样本中对 31 个有同文件函数依赖的样本做对照，原样补上 FIR 指向的辅助函数，新增 14 个通过。共 189 个可在当前降级策略和实验前端下验证。
- 对没有执行标记的 82 个声明，只改包名重试，78 个通过。随后恢复上游包名，在另一份实验编译器中对确实有 Kotlin 源码的顶层函数优先采用源码分派。原 189 个和新增的 78 个可以一起通过。此改动仅存在于[实验脚本](../tests/stdlib/source_first.py)，建议正式接入时使用可信 SDK 模块及已解析符号身份作为条件。

| 同一模块的联合构建 | 实测目标函数 | 结果匹配 | 覆盖范围 |
|---|---:|---:|---|
| 实验前端 + 当前降级策略 + GC 压力 | 189 | 3,024 / 3,024 | 9 个来源文件，另含 2 个辅助声明 |
| 实验前端 + 源码优先 + GC 压力 | **267** | **4,272 / 4,272** | 10 个来源文件，另含 2 个辅助声明 |
| 源码优先 + 普通 Arena + no-gc + 单线程 | 261 | 4,176 / 4,176 | 6 个 coerceIn 重载单独验证为编译期拒绝 |

每个函数运行 16 个输入。无标记版的包名和所选声明逐字匹配发行源码，包装入口另加。对照版加入 C 计数回调，核对每次调用恰好命中一次、输出符合 JVM 结果且错误码为零。两个版本需要同时通过。三行的函数和输入有重合，不进行累加。完整合并包含 267 个受测函数，另有 2 个辅助声明，涉及 218 个集合包函数、18 个范围函数、18 个 kotlin 根包函数、8 个位运算及 5 个文本函数。集合包中 216 个来自 _Arrays.kt。

结果证明的是这些函数在有限具体类型与输入上的可复用性。没有覆盖任意泛型实参、全部边界、完整 ABI 和多线程交错。单声明目标文件数和联合实测数也不能相加。

### 仍需解决的具体问题

- **泛型特化后的空比较。** `Array<out T>.indexOf` 特化为 Int 时，生成代码比较 i32 与 kzt_Ref.none，Zig 拒绝。已在[最小独立程序](../tests/stdlib/fixtures/NullComparison.kt)中复现。处理时需保留求值副作用，并区分可空与非空实例。
- **Arena 内生成的错误消息。** Byte、Short、Int、Long、Float、Double 的 coerceIn 在非法范围路径构造带动态消息的异常。即使测试参数有效，编译器仍发现异常可能携带区域内存，6 个重载分别收到拒绝诊断。需要保证错误消息在清理后仍然有效。
- **内联和集合抽象。** 353 个受测函数中仍有 86 个未获执行证据。具体原因包括 Iterable、ListIterator、indices 和 lastIndex、非局部返回、默认参数与重载选择。部分失败来自单声明测试无法提供完整的依赖。不能将这 86 个标记为必须重写。
- **数据与生命周期。** 上游平台实现中的对象身份、数组槽位重置、反射、同步以及外部调用约定需要独立验证。复用 Kotlin 源码和复用 Kotlin/Native 的内存模型是两项独立决策。

## 5. 数据与复测

[审计工具](../tests/stdlib/README.md)记录了获取、校验、编译、分派对照和复现方式。`build/reports/stdlib-2.5.0/index.html` 可离线检索全部声明及源码链接。查询页使用四层口径，因而可选注解卡片显示 37 项，单独 commonMain 的数量是 36。导出的 CSV 使用 UTF-8。已独立重复源码、元数据、FIR、整文件编译检查，声明清单和图一致。
