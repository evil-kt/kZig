# 泛型参数依赖追踪

[布局与特化](layout-specialization.md) · [编译器工具](tooling.md) · [基准程序](../tests/bench/dependency.py)

追踪回答两个问题。一个泛型函数在什么位置用到了类型信息？给它不同的实参后，这些位置实际采用了什么表示、偏移或方法目标？

声明级摘要和类型依赖已用于[提前分组](physical-functions.md)。调用者仍按逻辑签名检查参数，后续的效果、生命周期与能力分析按物理函数执行。本页的测量记录了引入追踪时的独立成本，早于提前分组。

## 一个例子

```kotlin
import kzig.*

@ValueInterface interface P { fun score(): Int }
data class A(val n: Int) : P { override fun score() = n + 1 }
data class B(val n: Long) : P { override fun score() = n.toInt() }
data class Entry<K : P, V : P>(val key: K, val payload: V)

fun <K : P, V : P> read(e: ReadOnlyRef<Entry<K, V>>) = e.value.key.score()
fun <K : P, V : P> flip(e: ReadOnlyRef<Entry<V, K>>) = read(e)

@CExport fun probe(n: Int): Int {
    val x = Entry(A(n), B(1))
    val y = Entry(B(2), A(n))
    return flip(Ref(x)) + flip(Ref(y))
}
```

将源码保存为 `Example.kt` 后执行以下命令。

```sh
kzig compile Example.kt --dump-analysis --emit-index --profile-generics -o example.zig
```

`read` 中，只有 K 直接决定 `score` 调用目标。V 参与 `Entry<K,V>` 的布局，自适应排序可能把较宽的 payload 放到前面。macOS arm64 上，`Entry<A,B>.key` 的偏移为 8，`Entry<B,A>.key` 的偏移为 0。`flip` 通过 `read<K=V,V=K>` 转发参数，方法依赖回到 `flip.V`。即使 K 和 V 恰好绑定到相同类型，映射仍按声明中的参数符号区分。

## 数据和开销

1. 普通函数没有单独的依赖摘要。对用户源码中的顶层泛型函数，编译器在替换参数之前遍历一次已解析的 K2 IR。只记录消费类型的操作和泛型调用边。已经取得的 Int 进入整数循环，不会因为它来自某个泛型方法就继续传播方法依赖。
2. 每个参数用整数掩码记录直接使用、通过组合类型使用、经调用转发的依赖。组合类型以表达式和形参序号表示。工作队列只在掩码增加时重新处理调用者，递归传播不复制被调用函数的依赖点。
3. 在布局、效果和函数分组完成后，按需解析已有的具体 IR 操作。正常编译只解析有多种实参组合的声明。`--dump-analysis` 或 `--emit-index` 也解析只有一种实参组合的声明。表示和字段路径的解析缓存只在本次编译中有效。多个实例可以共享同一项事实。
4. 静态摘要表达可能需要的信息，具体解析结果表达实际使用的表示。比如按值装箱需要识别具体类型，普通 class 转成 Any 可以复用已有句柄。各层掩码存在交集，不能把各层的项数直接相加。调用点展开的模板有声明摘要，没有单独的物理函数。没有实例的声明没有具体解析结果。未能解析的操作保留为 `unknown`，不能用于证明实现等价。

`--emit-index` 在有追踪数据时增加 `genericDependencies`，其余索引字段仍然可用。

| 索引字段 | 读法 |
|---|---|
| `declarations` | 每个模板包含声明、位置、稀疏的 `sites` 和 `calls`。ID 是当前编译内的序号，重载按声明区分 |
| `parameters` | `direct`、`composite`、`forwarded` 和按位或后的 `mask`，各自按参数声明顺序排列 |
| `subject` | `type` 记录类型表达式，`parameters` 是用到的形参序号，直接引用形参时还有 `direct` |
| `resolutions` | 用 `template` 找到模板。`facts[i]` 是第 i 个依赖点在顶层 `facts` 字典中的下标。`targets[i]` 对应第 i 条调用边的最终实现 |
| `stats` | 模板、参数、依赖点、调用边、解析实例和去重事实的数量，以及表示与字段缓存的命中和未命中次数 |

`symbol` 指向具体实例对应的 IR 函数，`implementation` 是最终选中的 Zig 实现。多个擦除前的实参组合可指向同一个符号，逻辑实参可通过 `genericUses` 查询。偏移以值或对象载荷的起点为基准，展平后的投影列出物理叶字段。`layout#` 和各类序号只在单次分析内可比较。

掩码由 [DependencyFlag](../compiler/ir/src/main/kotlin/org/kzig/ir/TypeDependencies.kt) 定义。最低位开始依次为表示、大小、对齐、字段偏移、方法、类型身份、GC 扫描、内存访问、步长、未知。`--dump-analysis` 输出可读名称。

## 测量

`--profile-generics` 输出 `dependencyTimeNs` 与 `dependencyAllocatedBytes`。它们覆盖模板收集、掩码传播与布局后解析。构造监测器、常规降低过程中绑定已有 IR 的少量操作和打印报告不计入阶段计时。字节数是编译器当前 JVM 线程在测量区间的累计分配量，无法读取时显示 `unavailable`。它不代表存活堆大小、峰值 RSS 或目标程序开销。时间和字节数都不进入索引、缓存或确定性的分析文本。

`--no-generic-tracking` 关闭详细追踪和报告，保留分组必需的声明扫描，不改变泛型约束、警告、特化与擦除规则。它和 `--profile-generics` 互斥。当前版本的 `--profile-generics` 只统计声明扫描与报告解析，不代表完整分组流水线。

```sh
./gradlew :tools:cli:installDist
python3 tests/bench/dependency.py
```

使用 JDK 21。脚本从安装目录读取 CLI 和编译器 JAR。每个输入在同一个 JVM 内交替开关追踪，预热 12 轮，测量 12 轮。每对样本后另运行一次独立插桩编译，逐次比较三个版本的 Zig 和 C 头文件。完整编译时间包括读取和发布文件，排除 JVM 启动、校验和索引导出。`--quick` 仅验证流程。原始数据保存在 `build/dependency-bench/run-*/times.csv`，负编号表示预热样本。`paired_delta_pct` 是各对相对变化的中位数，`q1_pct` 和 `q3_pct` 给出四分位范围。

### 2026-12-29 测量结果

Apple M1 Pro、32 GiB、macOS 15.4 arm64、GraalVM CE JDK 21.0.2，JVM 堆上限 640 MiB。9 组输入分别测关闭、开启、独立插桩三种模式。共 648 次编译，所有同组的 Zig 与 C 头文件逐字节一致。下面是预热后追踪阶段的中位数。完整构建数据和分位数见[汇总 CSV](measurements/generic-dependencies-20261229.csv)。

| 程序 | 追踪耗时 | 追踪期间线程累计分配 |
|---|---:|---:|
| 无泛型对照 | 0 µs | 0 B |
| 1 个小值类型 | 84.9 µs | 4,560 B |
| 16 个小值类型 | 116.3 µs | 10,088 B |
| 64 个小值类型 | 164.8 µs | 25,392 B |
| 64 个小值类型，函数内含循环 | 189.2 µs | 25,584 B |
| 16 个类型，4 种布局 | 115.4 µs | 10,472 B |
| 16 个不同的方法目标 | 119.9 µs | 14,704 B |
| 强制擦除的 64 个类型 | 103.5 µs | 5,384 B |
| 24 层调用链，每层 16 个实例 | 424.4 µs | 148,704 B |

另外对照了[上一轮泛型基准](generic-benchmarks.md)留存的 33 组结果。Kotlin 源码重新编译后，Zig 与 C 头文件摘要逐组一致，特化统计没有变化。`small64` 的 64 个同布局实例共用一份声明摘要，只记录两个参数和一个返回值，三者在这批实例中都解析成同一种物理表示。`mixed16` 也是三个依赖点，解析出四种表示。

插桩范围之外的工作也有开销。例如调用链场景中，完整编译的配对线程累计分配差值中位数约为 262 KiB，追踪区间自身约为 145 KiB。两者的测量边界不同。

主机负载较高。除去无泛型对照，8 组共 96 对完整编译的墙钟时间相对变化中位数为 +4.79%，四分位范围为 −17.37% 至 +33.17%。使用当前线程 CPU 时间计算则为 +0.15%，范围为 −5.54% 至 +5.88%。无泛型对照也有很大波动。这批数据适合估计追踪阶段的量级，无法从完整编译计时中分离出稳定的净增量。`cpu_delta_pct` 使用编译器主线程计数，不含其他 JVM 线程的 CPU 时间。

[模板收集](../compiler/lowering/src/main/kotlin/org/kzig/lowering/DependencyCollector.kt) · [依赖解析](../compiler/analysis/src/main/kotlin/org/kzig/analysis/DependencyResolver.kt) · [回归测试](../compiler/driver/src/test/kotlin/org/kzig/driver/GenericDependencyTest.kt)
