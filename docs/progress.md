# 实施与复现记录

[项目首页](../README.md) · [任务状态](../TODO.md) · [验收矩阵](validation.md)

<a id="m0"></a>

## M0 · 编译器库与 CLI

2026-12-27 UTC 在 macOS arm64 上使用 Gradle 9.7.1、JDK 21 工具链、Kotlin 2.5.0。执行 `./gradlew projects` 确认六个实现模块，再用 `./gradlew clean check :tools:cli:distZip --offline` 从干净的工程构建目录完成 28 项 Gradle 任务。此时共 11 个测试，无跳过、无失败。首次运行需在线解析依赖。后续新增测试会改变数量。

| 任务 | 可复查的证据 |
|---|---|
| M0.01–02 | [模块清单](../settings.gradle.kts)与 [SourceTest](../compiler/core/src/test/kotlin/org/kzig/core/SourceTest.kt) 检查 Windows 路径、BOM、换行、代理对和边界 |
| M0.03–08 | [样例](../tests/testData)与 [SourceCompilerTest](../compiler/driver/src/test/kotlin/org/kzig/driver/SourceCompilerTest.kt) 覆盖 S01–S04、S06、S07，检查 FIR、调用目标、行号、签名、输出快照和错误位置 |
| M0.09–11 | 同一实例以成功、失败、成功顺序编译。[CliTest](../tools/cli/src/test/kotlin/org/kzig/cli/CliTest.kt) 覆盖 S05–S07，通过独立进程启动安装包、限制 PATH、跨目录比较 API 输出，验证失败写入与旧文件保护 |
| M0.12 | `tools/cli/build/install/kzig/bin/kzig` 和 `tools/cli/build/distributions/kzig-0.1.0-dev.zip` 均由 Gradle 生成。主机代码在 JAR 中，用户程序只写出 Zig 源码 |

### K2 适配实测

设置 `noJdk = true` 时，JVM 内建的 `kotlin.Int` 和 `AnnotationTarget` 会因缺少父类型 `java.io.Serializable` 产生 K2 错误。当前用宿主 JDK 解析 JVM 内建声明，禁用自动探测标准库，显式传入随发行包携带的 Kotlin stdlib。K2 解析成功不保证目标有对应实现。`JvmFir2IrPipelinePhase` 之后直接读取模块，不运行 JVM lowering 或 JVM 代码生成。

<a id="m1"></a>

## M1 · 多模块与可选 KLIB

- M1.01–04 由 [ModulesTest](../compiler/driver/src/test/kotlin/org/kzig/driver/ModulesTest.kt)、[Flow.kt](../tests/testData/inputs/Flow.kt) 和 [C 调用方](../tests/native/flow.c) 验证 B01、B02。支持直接依赖、调用处可见性诊断、包和重载、整数与布尔运算、局部变量、条件、while、do-while、常见整数区间、具名参数与扩展函数。用 64 位内部计数器处理 Int 的区间端点。中间表达式有副作用时按源码顺序保存实参。
- M1.05 使用 K2 自带的 KLIB 序列化器、Kotlin/JS 的内建 KLIB 和 IR 读取阶段。实测[注解、泛型、内联体、可见性、符号与相对路径](../compiler/frontend/src/test/kotlin/org/kzig/frontend/cache/KlibAdapterTest.kt)。没有调用 JS 代码生成。依赖的反序列化顺序可不同，因此以源文件和声明位置为准。
- M1.06 由 [CacheTest](../compiler/driver/src/test/kotlin/org/kzig/driver/CacheTest.kt) 验证 B03、B04。缓存对当前编译器和本地可信目录有效。每个模块按工具链、管线版本、内建、源码、逻辑路径、依赖的内容键保存 KLIB 与校验和。验证标记绑定最终程序，命中后重新执行全程序分析并核对输出摘要。没有缓存目标文件、字段偏移或 Zig 源码。
- 首次编译先走 JVM 配置下的 K2，再对照 KLIB 回读结果。缓存只用于可完整往返的程序。源码存在诊断、请求调试转储、多个根模块、平台内建不一致或损坏时保留源码路径。冷构建因两次前端处理会变慢。小规模样例的端到端计时见[实验记录](experiments.md)。首轮只对源码模块的函数和已支持声明做可见性检查，未开放任意第三方 JVM 制品。
- [CLI 实测](../examples/modules) 无缓存、首次 `--cache build/klib-cache`、再次复用三次输出一致。首次显示 `built: kzig_builtins`、`built: src_math`、`built: src_main` 和 `verified: src_main`，第二次显示 `hit: src_main (3 KLIBs)`。可删掉该目录重建。

<a id="m2"></a>

## M2 · C ABI 原生实测

2026-12-27 UTC 在 macOS 15.4、arm64-apple-darwin24.4.0、Apple Clang 16、[Zig 0.17.1](https://ziglang.org/download/) 上完成 M2.01–05。工具外的 [run.py](../tests/native/run.py) 调用已安装的 kZig 生成源码及 C 头文件，用 `zig build-obj` 和 `zig build-lib -static` 生成对象与静态库。动态库由平台 C 链接器组合 PIC 对象和 C 提供方。

```sh
./gradlew check :tools:cli:installDist
python3 tests/native/run.py
```

| 用例 | Debug | ReleaseFast |
|---|---|---|
| C01–C03 | 两个导出 T，一个导入 U，直接链接通过 | 两个导出 T，一个导入 U，直接链接通过 |
| C04 | 对象、静态库、动态库调用方退出 0 | 对象、静态库、动态库调用方退出 0 |
| B01–B02 原生 | 跨模块、边界循环、调用次序通过 | 跨模块、边界循环、调用次序通过 |

`kt_add(20, 22)`、`kt_call_c(21)` 均为 42。`kt_add(INT32_MAX, 1)` 为 INT32_MIN。省略 C 实现时链接器报告缺失 `_c_twice`，可由头文件的导入注释定位至 `Sample.kt:6`。对象的全局符号只有 `_kt_add`、`_kt_call_c`、`_c_twice`，动态库依赖 libSystem。`build/native/commands.log` 保存每次执行的命令、输出和退出码。分模式的 `symbols.txt`、`missing-symbol.txt`、`dependencies.txt` 与产物位于同级子目录。

本阶段 `./gradlew check` 共 19 个测试通过。尚未实测其他宿主平台。

<a id="m3"></a>

## M3 · 类型和布局

- M3.13–14 [泛型参数依赖追踪](generic-dependencies.md)已接入[函数体生成前的分组](physical-functions.md)。保留每个逻辑调用的类型和约束，每个物理组只生成一个函数体。未启用自动擦除。
- M3.15 [区域分析](specialization-regions.md)支持单独观察循环、分支和直线计算的依赖与边界，按可达物理实现估算剩余共享机会。默认关闭，只提供编译期统计。
- M3.16 [部分特化](partial-specialization.md)可选提取完整标量循环、条件和直线运算。保留调用者的具体方法目标、非标量存储和 C ABI。
- M3.17 [按需区域分析](demand-regions.md)在物理实现分组后筛选。显式分析仍能导出全部模板进行对照。

- M3.01 在 [FIR 状态变换](../compiler/frontend/src/main/kotlin/org/kzig/frontend/fir/ValueClasses.kt) 中记录 value class 的完全限定名，解除 JVM 对该类的值表示要求。实测 Kotlin 2.5.0 的 `fullValueClasses` 单独启用时仍拒绝可变构造属性。kZig 保留原始语法，由 [IR 类型收集](../compiler/lowering/src/main/kotlin/org/kzig/lowering/Types.kt) 和后端决定值或身份表示。声明支持向主构造器提供字段，暂不支持自定义访问器与任意初始化块。归档 S03 的 Long 已可导出，正式负例换成了 Int?。
- M3.02–04 [RecordsTest](../compiler/driver/src/test/kotlin/org/kzig/driver/RecordsTest.kt) 对照同一个库缓存中两种最终布局，验证约束路径、嵌套扫描信息、只读位置、身份运算、递归与不兼容字段错误。`--dump-layout` 给出字段和扫描偏移。`--default-c-struct` 对整个最终程序中的值记录施加 C 约束。Zig 使用有明确顺序的 `extern struct` 表达两种布局，每种都产生编译期大小、对齐和字段偏移检查。
- T01–T03、T07 [Records.kt](../tests/testData/inputs/Records.kt) 与 [records.c](../tests/native/records.c) 在 Debug、ReleaseFast 下验证身份与复制、构造副作用顺序、按值双向 C ABI。A 的大小、对齐、数组步长为 12、4、12，字段偏移为 0、4、8。B 包含 A 和一个 Int，大小 16。
- T04 [Collections.kt](../tests/testData/inputs/Collections.kt) 和 [collections.c](../tests/native/collections.c) 验证连续数组、列表增长、反向 List 视图与值复制。长度 1、34、4096 的程序均按预期运行。当前以固定数组、可扩容缓冲区和反向视图为首批表示，未覆盖完整 List API。
- 这一阶段的身份对象与数组先使用 C 入口控制的调用期分配器，体现在[上下文](../runtime/memory/context.zig)和[序列](../runtime/stdlib/sequence.zig)。C 导出参数不接收该隐式分配器。后续 GC 和显式区域另行验证。

- M3.06–07 [Generics.kt](../tests/testData/inputs/Generics.kt) 与 [原生断言](../tests/native/generics.c) 覆盖 T05–T06。两个身份类型复用 `id` 和 `Holder` 的擦除表示。值参数 `XY` 单独生成 `id`，内联 `reified` 的两次类型测试各有具体实现。`--dump-analysis` 在该用例报告 3 个值实例、1 个擦除函数实现、5 个值装箱点、1 个虚调用点。统计为静态站点数。
- Zig 0.17.1 arm64 首次实测 `generics.zig` 共 254 行。Apple `size` 报告对象的 `__TEXT` 在 Debug 和 ReleaseFast 下分别为 1,236,271 与 3,004 字节，包含工具链辅助代码。测试脚本保存 `generics-size.txt`。两种模式下 `polymorphic(13)` 均为 42。以上数字只描述首轮用例，未给出普遍的性能结论。
- 当前采用闭世界的直接调用或类型标识分派。普通接口与 Any 支持装入值副本和共享身份对象。泛型先支持常用的具体参数、主构造属性与顶层函数，不含通用泛型方法、星投影和接口继承体系。具体规模以[测试](../compiler/driver/src/test/kotlin/org/kzig/driver/GenericsTest.kt)为准。

- M3.08 [对象模型](types.md#object-header)由[编译器测试](../compiler/driver/src/test/kotlin/org/kzig/driver/ObjectModelTest.kt)检查布局、恢复检查和效果，由[程序](../tests/testData/inputs/ObjectModel.kt)和 [C 端断言](../tests/native/objectmodel.c)检查派发、同布局不同类、值装箱、快照、自管对象及共享根释放后的存活。macOS arm64 上，1 KiB 严格区内一个 8 B 身份对象、一个 48 B 序列描述符和 121 个 8 B 引用恰好填满缓冲区。具体字段和泛型字段的容量一致。

- M3.09–11 [展平用例](../tests/testData/inputs/Flat.kt)与 [C 调用方](../tests/native/flat.c)验证 16、12、8 B 三种步长，以及字段借用、异常写回、构造副作用、快照和 1 KiB 容量。[函数复用用例](../tests/testData/inputs/Sharing.kt)与 [C 调用方](../tests/native/sharing.c)验证 18 个逻辑实例发出 14 个实现。传值选择和递归调用可以共享，类型标签、方法目标不同的实现保持分离。声明约束和统计说明见[布局与泛型](layout-specialization.md)。

<a id="m4"></a>

## M4 · 借用和区域

- M3.05、M4.01–02 [RefMembers](../compiler/frontend/src/main/kotlin/org/kzig/frontend/fir/RefMembers.kt) 借助 FIR 的实验性顶层声明生成接口，在成员解析时暴露 Ref 目标的公开属性和普通方法。使用 `import kzig.*`。通过 [ReferencesTest](../compiler/driver/src/test/kotlin/org/kzig/driver/ReferencesTest.kt) 和 [Refs.kt](../tests/testData/inputs/Refs.kt) 验证 R01–R03。固定数组元素可取址，列表一律不提供持久元素地址。`val` 绑定的值位置只读。`r.value` 优先指向引用自身，访问同名目标字段用 `r.value.value`。
- M4.03 普通 Class 与显式 Ref 采用[低两位和描述符](experiments.md)。[地址往返测试](../runtime/memory/ref_test.zig) 覆盖直接、本地、共享、内部字段和空值。稳定强根、域检查与共享访问见 [M7](#m7)。
- M4.04 [函数摘要](../compiler/analysis/src/main/kotlin/org/kzig/analysis/Effects.kt) 用工作队列处理递归，记录参数读写、返回来源和保存关系。`link(parent,child)` 和递归转发都得到 `NONE write=[0] store=[1->0]`。未知 C 调用保守处理。`@NoEscape` 和 `@Isolated` 是调用方需保证的外部函数契约，编译器没有验证第三方机器码。
- M4.05–09 [生命周期分析](../compiler/analysis/src/main/kotlin/org/kzig/analysis/Lifetimes.kt) 和 [ArenasTest](../compiler/driver/src/test/kotlin/org/kzig/driver/ArenasTest.kt) 检查标准区域的外部只读、严格区域、自管通道、浅复制、嵌套和同步 complete。未支持的闭包、协程和悬置交接会拒绝编译。分析对控制流合并采取保守策略，尚未覆盖所有别名形态。
- M4.10 [函数分配约束](effects.md)使用独立推导的效果检查 `@NoAlloc` 和 `@NoGcAlloc`。[编译器测试](../compiler/driver/src/test/kotlin/org/kzig/driver/AllocationConstraintsTest.kt)验证定义处错误、递归与虚调用、嵌套列表、内联展开和跨模块缓存。[固定容量测试](../tests/sdk/limits.py)让受约束的 Core 集合操作在严格 Arena 内运行。Debug 和 ReleaseFast 下各通过 7 项原生检查。

- M4.11 [函数约束测试](../compiler/driver/src/test/kotlin/org/kzig/driver/FunctionConstraintsTest.kt)覆盖 `@NoThrow`、`@NoBlock` 和 `@NoShared` 的定义处检查、调用点条件、组合、接口继承和跨模块缓存。[异常用例](../tests/testData/inputs/Exceptions.kt)中的 `choose` 在内部处理算术异常与自定义异常，仍可满足三条约束。

<a id="m5"></a>

## M5 · 运行时与边界

- [Arenas.kt](../tests/testData/inputs/Arenas.kt) 和 [arenas.c](../tests/native/arenas.c) 通过仅测试时注入的 `kzig_trace` 记录事件。1/2 为区域进入和释放，3/4 为严格主体进入和退出，5/6 为自管分配和显式释放，7 为调用 complete。嵌套为 1122，提前返回和空区域均为 12，严格回调为 13472。严格主体使用固定缓冲区，不向托管分配器回退。
- M5.01 [可达性与裁剪](../compiler/analysis/src/main/kotlin/org/kzig/analysis/Capabilities.kt) 结合调用图和入口的分配上下文选择能力，见[配置测试](../compiler/driver/src/test/kotlin/org/kzig/driver/ProfilesTest.kt)。
- M5.03–06 [Exceptions.kt](../tests/testData/inputs/Exceptions.kt) 和 [exceptions.c](../tests/native/exceptions.c) 验证多条退出路径，含嵌套 catch、子类型、保留异常身份的重抛、finally 改写返回、循环退出、异常清理、预算耗尽、除零与数组越界。当前自定义 Throwable 子类限无额外字段，支持固定消息以及向父类转发消息和异常原因。尚未复刻 JVM 栈轨迹或任意异常对象字段。
- 可能失败的导出函数会生成显式结果包装，错误时给 C 返回零值。立即在当前线程读取 `kzig_last_error()`。0 成功，4 参数，5 状态，6 算术，7 索引，8 类型转换，10 内存不足，12 数组越界，19 断言失败，20 未初始化属性访问，21 并发修改，100 起为当前程序的自定义异常。查询必须紧跟相应调用，普通不可抛错导出不设置状态。
- M5.07–08 [Strings.kt](../tests/testData/inputs/Strings.kt) 和 [strings.c](../tests/native/strings.c) 验证 UTF-16 码元、代理对、内嵌零、字符数组、子串与 UTF-8 往返。`readUtf8` 接收借用地址和字节长度，`writeUtf8` 接收目标缓冲区和字节容量，成功返回实际字节数，不写终止符。长度零允许空输入。编码错误和不足的容量不会写入目标。调用者保证地址有效并负责释放。首批 String、Array、ArrayList、List、Pair 复用 Kotlin 声明与调用语法，目标侧实现按需提供，尚未直接复用整套 JVM 标准库源码。

### 自管与严格区域的故障注入

[单槽观察器](../tests/native/manual_observer.zig)、[自管测试](../tests/native/manual.c) 与[程序](../tests/testData/inputs/Manual.kt) 验证了丢失别名、宿主对象被回收、显式释放和部分失败。丢失唯一别名后测试分配器仍被占用，由测试显式复位。第二次分配失败产生错误 10，第一次分配在 finally 中释放。通过 `SelfHostMemory.attach<Byte>` 借用 C 缓冲区时，调用方保证容量与实际内存一致。未授权释放挂接地址。

在 [Arenas.kt](../tests/testData/inputs/Arenas.kt) 中向严格区域传入 96 字节外部缓冲区。测试确认头尾保护字节不变，隔离期间托管分配、回收请求、共享登记和共享等待均为零。借用准备和 complete 在隔离区外。耗尽时走显式异常路径。没有保证任意外部回调或 OS 调度的实时性。

<a id="m6"></a>

## M6 · 线程私有的精确标记清扫

[运行时](../runtime/gc/heap.zig) 使用 16 KiB 数据页和外置元数据。16 至 256 字节按 16 字节分级，之后分为 512、1024、2048 字节。更大对象独占大块。分配与标记使用独立位图，同布局页共用扫描函数，异构页才添加每槽扫描函数表。因此早期文档中 1.17% 的假设开销不适用于这个实现。

- `zig test runtime/gc/heap_test.zig` 覆盖页边界、位图尾部、跨分配点根、整数伪指针、内联字段、单独保留内部地址、循环、独立线程退出。当前在最外层 C 调用期间挂接线程私有堆，嵌套入口复用，最外层返回后解绑。
- [Local.kt](../tests/testData/inputs/Local.kt) 和 [local.c](../tests/native/local.c) 在 `--gc-stress` 下验证编译器生成的临时根、返回值与根帧。第一次受测时 `try { Node(42) } finally { Node(5) }` 的中间结果漏根。增加待定结果和待定返回值的根后，回归程序在本机返回 42。通过 `KZIG_GC_STRESS=1 python3 tests/native/run.py` 可对全部原生案例应用该选项。

- M6.03、M6.05、M6.06 初版共 7 个 Zig 独立测试通过。`KZIG_GC_STRESS=1` 首次在 Debug、ReleaseFast 两种配置下通过全部 24 组 C 入口运行。普通 Class 分配后同样使用标签，保留 C 结构体纯载荷。独立线程进度、标记队列故障和 `--optimize-temporaries` 的对照见[实验记录](experiments.md)。优化只适用于可证明的叶入口。当前帧中未主动结束的根可能存活至词法作用域结束。

<a id="m7"></a>

## M7 · 共享 GC 与进入协议

- [共享协调器](../runtime/gc/shared.zig) 和 [8 个独立测试](../runtime/gc/shared_test.zig) 覆盖 H01–H07。闭合入口后等已登记访问者交接，冻结独立的根快照，释放协调锁后执行扫描和清扫。标记期间纯本地计算继续，首次进入者等待，已登记只读线程停车。隔离线程与协调器分别等待对方完成主体工作，两种时序均可结束。阻塞取锁前交接，恢复时保留嵌套深度。
- [共享程序](../tests/testData/inputs/Shared.kt) 与 [C 调用方](../tests/native/shared.c) 在三个读取线程和一个回收线程上验证跨入口发布、显式和隐式引用、接口分派、多级字段、内部字段借用、类型不匹配、复用旧槽、并发回收及退出。每个读取线程 200 轮，每轮分别调用两条读取函数。令牌只在当前程序、当前进程内有效。撤销根不会撤销已经取得的独立强引用。
- `GlobalMemory { … }` 创建共享对象。`GlobalMemory.root(value)` 保存显式强根，`token` 取得进程内整数令牌，`open<T>` 校验版本和类型，`release` 撤销该根。`GlobalGC.collect()` 同步回收。Local GC 有效枚举后通过精确根重建当前线程已有的共享保活表。共享发布路径检查私有边，线程退出撤销冗余记录。
- H08 的测量数据及取舍见[对照实验](experiments.md)。当前是封闭程序的实验实现，协程、任意外部阻塞调用、隐式第三方回调以及无同步数据竞争不在已验证保证内。

<a id="m8"></a>

## M8 · 目标验证

`python3 tests/platform/run.py --boot` 已在 QEMU 11.2.0 TCG 下启动 x86_64 UEFI、AArch64 UEFI 与 AArch64 virt 裸机，详见[平台复测指南](platforms.md)。三份产物均使用 `--nostd --no-runtime --no-gc --no-exceptions --single-threaded`。二进制与宿主工具分离。未在真实固件或物理开发板上测量。

<a id="f01"></a>

## F01 · 分析与降级分离

起步阶段的 `:compiler:ir` 同时依赖 K2、保存模型和运行全部分析。随布局、摘要、作用域与跨堆检查增加，需要脱离前端单独测试这些算法。拆分后 [lowering](../compiler/lowering) 读取 Kotlin IR，[ir](../compiler/ir) 保存一次编译的模型，[analysis](../compiler/analysis) 只依赖模型与公共契约，[driver](../compiler/driver) 协调各阶段。`./gradlew :compiler:backend:zig:dependencies --configuration compileClasspath` 确认输出器不再传递依赖 `kotlin-compiler-embeddable` 或 `kotlin-build-tools-api`。

- 对照拆分前后的 Sample、Records、Refs、Arenas、Local、Shared，12 份 Zig 和 C 头文件逐字一致。
- [独立测试](../compiler/analysis/src/test/kotlin/org/kzig/analysis/ProgramAnalysisTest.kt) 以固定种子验证 250 组标量布局、嵌套引用偏移与 80 个函数组成的递归环。拆分完成时 `./gradlew check` 通过 40 项测试。
- [跨模块分配测试](../tests/testData/contexts) 让同一库函数在三种上下文中执行。包含对象构造、数组列表扩容、Any 装箱和字符串转换。标准和严格区域的托管分配计数均为零，LocalMemory 路径观察到托管分配。三个入口计算相同结果。外部结果用独立数组副本跨区域传出。
- [区域边界审计](../compiler/driver/src/test/kotlin/org/kzig/driver/RegionEdgeTest.kt) 固定了 5 个误放行和 1 个误拒绝。重点为隐藏的 Scope 切换、值方法写回、只读引用藏入容器和跨函数 GlobalMemory 结果。单次测试通过不构成生命周期系统的完整安全证明。

## 整数差分回归

[差分脚本](../tests/differential/run.py) 在相同输入上分别调用随发行包携带的原版 JVM 后端与 kZig，再编译并执行 Zig 的 Debug 和 ReleaseFast 版本。以 `python3 tests/differential/run.py` 运行默认种子。增加 `--seed N --functions 96` 可复测扩展批次。测试使用固定边界值和随机有符号整数，覆盖算术回绕、除法、余数、移位、布尔短路、条件和循环。每轮将源码、输入、输出与首条不一致记录到 `build/differential`。

| 种子 | 函数 | 输入对 | 每种模式比对数 | 结果 |
|---|---:|---:|---:|---|
| 4938313 | 57 | 377 | 21,489 | 一致 |
| 1、73、2718、2147483647 | 各 105 | 各 377 | 合计 158,340 | 一致 |

每种模式合计 179,829 次结果比对。上述差分只对共同的 Int 子集成立，不把 Kotlin/JVM 用作 kZig 特有的值语义或内存模型的判定标准。

<a id="f02"></a>

## F02 · Gradle 和 IntelliJ 预览

[Gradle 插件与独立 IDEA 模块](tooling.md)使用不同的集成边界。Gradle worker 直接运行编译器，IDE 插件读取经过源码摘要校验的构建索引。已通过 Gradle TestKit、索引读取与陈旧检测，新增了构建缓存失效、已打开文档刷新和未保存依赖检查，IDE ZIP 通过本地 Plugin Verifier 1.411 对 IU-263.7307.200 的检查。编译结果中的提示不等于交互式编辑状态。还未在用户的 IDE 实例中加载插件。

## 后续补充验证

- [数值](../tests/native/scalars.c) 使用 19 个原生断言检查 Long、移位、窄化、字符、浮点转换、特殊值和保留字。数据类的 17 行文本、哈希与浮点输出也纳入了 JVM 差分脚本。
- [类体初始化](../tests/testData/inputs/Initializer.kt) 按参数、属性与 init 的源码顺序执行。普通赋值复制状态，`copy` 重做初始化。显式默认参数与具名参数的调用顺序见 [Defaults.kt](../tests/testData/inputs/Defaults.kt)。初版不开放初始化完成前的 this 外传。
- [作用域较短的地址](../tests/testData/inputs/Lexical.kt) 覆盖分支退出、循环退出、延迟初始化与取址后的重新赋值。临时变量寿命不够时，即使引用没有跨出函数也会改变其存储策略。
- [协变容器](../tests/testData/inputs/Variance.kt) 通过只读视图保留原缓冲区，只在读取时转换元素。测试了列表扩容、替换、反向视图和对象身份。[可变接口](../tests/testData/inputs/Mutating.kt) 在装箱时复制值，复制接口绑定后共享同一盒子。具体值变量仍独立。身份类的接口别名仍持有原对象。
- [随机对象图](../runtime/gc/graph_test.zig) 在三种页查找模式下分别重放 8 个种子，共 240,000 步变更。独立的整数邻接表计算可达集合。详见[基准与 RSS](experiments.md)。
- `python3 tests/distribution/run.py` 在含空格的独立临时目录解压发行包，用空用户目录与空 Gradle 缓存核对启动、产物、失败保留以及 KLIB 冷热构建。

## 扩展验收

按[原生构建](direct.md)准备好独立 Driver 后，从项目根目录运行 `./gradlew verifyKZig`。它包含主机检查、源码和 CLI 打包、发行包解压测试、独立 Driver 和源码的常规及 GC 压力测试、JVM 差分、配置裁剪及跨平台检查。成功后读取 `build/reports/kzig/summary.md` 和 `build/reports/kzig/evidence.json`。后者逐项列出本轮原生程序、宿主模块、Zig 运行时与差分数量。上面各里程碑的数字记录当时的验收子集。

含本机工具链路径的复测方式如下。IDEA SDK、Rosetta、固件与 Linux 内核的要求参阅[工具集成](tooling.md)和[平台说明](platforms.md)。这条命令用于本次 macOS 工作区。未准备本地工具链的环境可以按首页安装并调整参数。

```sh
./gradlew verifyKZig \
  "-Pkzig.zig=$PWD/.kzig/toolchains/zig-aarch64-macos-0.17.1/zig" \
  -Pkzig.boot=true -Pkzig.linuxBoot=true -Pkzig.rosetta=true \
  "-Pkzig.ideaHome=$HOME/Applications/IntelliJ IDEA.app/Contents" \
  :tools:intellij-plugin:build --configuration-cache --warning-mode fail
```

### 语言与工具

- [源码内联](../tests/testData/inputs/Inline.kt)覆盖参数转发、默认回调、扩展接收者、嵌套、异常和非局部返回。[跨模块清理](../tests/native/scoped.c)分别校验成功、失败和提前返回时的释放记录。返回已经被 finally 释放的自管句柄会被拒绝。
- [枚举](../tests/testData/inputs/Enums.kt)、[可空值](../tests/testData/inputs/Optional.kt)、[嵌套类型参数](../tests/testData/inputs/TypeArguments.kt)、[安全转换](../tests/testData/inputs/Erased.kt)和[动态文本](../tests/testData/inputs/ErasedText.kt)均参与 JVM 对照。不能借助 `as?` 从装箱值恢复 Ref 权限。
- [只读权限](../compiler/analysis/src/main/kotlin/org/kzig/analysis/Permissions.kt)在摘要收敛后检查返回别名、保存在结果里的源参数和虚调用目标。检测范围包括多层包装、数组、条件和异常分支。独立创建的深副本仍能写入。
- [固定数组与 C](../tests/native/buffers.c)在 C 端检查布局，重入 kZig 触发本地和共享回收之后才写回。列表转换时复制。外部参数表达式在交出共享访问资格之前求值。
- [阻塞输入](../tests/native/blocking.c)让写入端等共享回收完成才发送下一行。额外输入测试含空流、CRLF、跨缓冲区的多字节字符、长行、尾行、错误编码和一万行连续输入。
- [异常跟踪](../tests/native/trace.c)覆盖重抛保留起始位置、并发线程隔离、截断和清除。异常消息允许由表达式产生。[测试程序](../tests/testData/inputs/Messages.kt)在传播期间分配新对象，另有主动触发 GC 的 finally 与 catch。
- [多程序构建](../tests/bench/launch.py)检查每组输出与单独启动 CLI 一致。KLIB 序列化模块补充 [synchronized 声明](../compiler/frontend/src/main/resources/kzig/KlibSync.kt)，只在编译器自己的序列化内建模块中启用 Kotlin 包。针对 web 库 println 重载不同，只收窄可证明两臂类型一致的 Elvis 表达式。仍要通过完整源码和缓存回读比对。

### 生命周期和回收

- [输入快照](../tests/testData/inputs/Snapshot.kt)验证共享及本地对象、多个入口指向同一对象的图、不同长度的环、ArrayList 扩容、可空字段、容量不足和通过 complete 送出副本。常规测试使用 20,001 个节点的深链，逐分配回收测试缩小链长，避免建链阶段的二次遍历成本。
- [对象图差分](../tests/testData/inputs/GraphWalk.kt)在四个可重现种子下共执行 16,384 次更新。每 32 步校验一遍槽位、别名、环、历史列表和异常返回路径。两个原生模式均与 JVM 逐行比对。
- [共享值转交](../tests/testData/inputs/SharedValues.kt)覆盖静态字符串、动态字符串、装箱对象和非零偏移的字段 Ref。4,096 个共享对象撤销父容器后，只留在本地列表的 2,048 项仍可读取。稳定根经不同 Ref 视图访问时都校验版本。直接跨线程传递句柄请使用[强根令牌](guide.md)。
- [原子指令](../tests/native/atomics.c)用四个工作线程核对最终计数、取到的旧值之和、比较交换和唯一胜者。[监视器](../tests/native/monitors.c)在等待线程让出共享访问与 C 回调重入时强制回收。两组程序在本机 Debug 和 ReleaseFast 各独立启动过 100 轮。
- [并行工作组](../tests/testData/inputs/Workers.kt)由目标程序启动和等待工作线程。[C 验证](../tests/native/workers.c)故意让第三个线程无法启动，确认前两个线程已经清理后才返回。多个工作线程抛错时核对所选异常、消息及调用路径。
- [弱槽测试](../runtime/gc/weak_test.zig)验证成功取得后保活、错配、版本回绕、登记失败、标记失败与 64 个受控并发时序。实验开关和[局部挂起任务](tasks.md)互相独立。
