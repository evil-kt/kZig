# 当前可用的 kZig 子集

[项目简介](../README.md) · [可运行用例](../tests/testData/inputs) · [运行时验证](progress.md) · [设计目标](decisions.md)

## 写一个普通程序

用 Kotlin 的 `.kt` 文件和顶层 `fun main()`，也可以接收[命令行参数](../examples/args/Args.kt) `fun main(args: Array<String>)`。参数数组不包含程序名，按 UTF-8 解码，保留空参数。入口可无返回值或返回 Int，后者的低 8 位作为进程状态。用 `print`、`println` 输出支持的值，用 `kzig.monotonicNanos()` 取得主机单调时钟读数。

```kotlin
fun main() {
    val total = List(6) { it + 1 }.map { it * 2 }.sum()
    println("total = $total")
}
```

准备好[原生适配器](direct.md)后，可用 `kzig build-exe examples/hello -o build/hello-app` 直接生成可执行文件。

需要查看 Zig 源码时，安装 [Zig 0.17.1](https://ziglang.org/download/) 后从根目录运行以下命令。

```sh
./gradlew :tools:cli:installDist
KZIG="$PWD/tools/cli/build/install/kzig/bin/kzig"
"$KZIG" compile examples/hello -o build/hello.zig
zig build-exe build/hello.zig -O ReleaseFast -femit-bin=build/hello-app
build/hello-app
```

## 调用 Zig 函数

用 `import zig.math.add` 即可调用同一源码目录下 `math.zig` 的 `pub fn add`。可直接运行 `kzig build-exe examples/zig-interop -o build/mixed`。[数组与字符串示例](../examples/zig-storage)展示了指针和切片的借用与复制规则。[结构体与泛型示例](../examples/zig-types)演示了如何构造 Zig 值、使用枚举和传入编译期参数。[批处理示例](../examples/zig-aggregates)用结构体切片修改指针字段指向的计数器，并保留未知枚举标签。文件组织、类型映射和分发方式见[从 Kotlin 调用 Zig](zig-interop.md)。

需要精确控制 ABI 时，可用 `import zig.types.*` 和 `import zig.native.stats.*`。见[原生类型投影与 Zig 反向导入](zig-projections.md)、[定长数组与错误处理](../examples/zig-projections)和[双向调用](../examples/zig-native)。

## 写一个 C 库

```kotlin
import kzig.CExport

external fun scale(n: Int): Int

@CExport
fun compute(n: Int) = scale(n) + 2
```

`--emit-header -o out.zig` 同时生成 `out.h`。`external fun` 的实现由调用方链接，`@CExport` 保留 C 符号。普通函数使用包与签名区分重名。若存在入口，编译器只为可达函数生成 Zig。见[最小双向测试](../tests/native/caller.c)。带错误返回协议的函数失败时返回数值零、false 或零初始化的 C 记录，立即查询当前线程的 `kzig_last_error()`。不会把 Kotlin 异常抛过 C 边界。

| Kotlin 签名 | Zig 表示 | C 头文件 |
|---|---|---|
| Byte、Short、Int、Long | i8、i16、i32、i64 | int8_t 至 int64_t |
| Char、Boolean | u16、bool | uint16_t、bool |
| Float、Double | f32、f64 | float、double |
| Unit 返回值 | void | void |
| `@CStruct` 值记录 | 有序 extern struct | 由头文件生成的 typedef |
| `SelfHostMemoryRef<T>` 参数 | 入站地址适配到借用描述符 | `T*`，`@CReadOnly` 对应 `const T*` |

整数加减乘按位宽回绕。移位数按 32 或 64 位掩码归一化，除零走 ArithmeticException。浮点转整数使用饱和与向零截断，NaN 转为零。[标量例子](../tests/testData/inputs/Scalars.kt)覆盖了这些边界。C 缓冲区以调用方负责的地址和显式长度传入，见 [UTF-8 往返测试](../tests/native/strings.c)。

指针参数支持标量和 C 布局记录。`SelfHostMemoryRef<Cell>?` 允许 C 传空指针，非空声明遇到空指针时返回错误码 4。借用只覆盖当前调用，不允许直接或通过下级函数释放 C 的地址。导入函数的 `@NoEscape` 只承诺不留存地址，仍可改写指针目标。只读参数需另标 `@CReadOnly`。见[指针示例](../tests/testData/inputs/Pointers.kt)与[C 地址往返验证](../tests/native/pointers.c)。

### 借用连续数组

```kotlin
import kzig.*

@CStruct data class Entry(val tag: Byte, var n: Int, val flags: Byte)

@NoEscape external fun adjust(
    @CBuffer entries: Array<Entry>,
    @CBuffer @CReadOnly delta: IntArray,
    offset: Int
): Int
```

C 端会看到两个指针，每个指针后紧跟一个 `int32_t` 元素数。数组为空时指针为 null。第二个指针指向 const 元素。普通可写参数要求不带变型的数组。元素必须是支持的非空标量或 C 布局的值记录，显式 Ref 和含托管引用的元素不会跨这个边界。

`@CBuffer` 限用于声明了 `@NoEscape` 或 `@Isolated` 的外部调用。原生函数不得保存地址、释放数组或越界。`@Isolated` 还要求不会回调托管代码、等待共享回收或执行未经验证的阻塞操作。动态列表先用 `toTypedArray()`、`toIntArray()` 等复制。见[源程序](../tests/testData/inputs/Buffers.kt)和[C 端检查](../tests/native/buffers.c)。

传入 C 前会按源码顺序计算所有实参并保活缓冲区。可以借用共享数组，依然需要应用负责对并发写入做同步。调用方无需了解引用低位标签。

## 类型、值和引用

用户泛型声明必须有具体上界，接受任意类型时请对相应参数使用 `@AllowAnyBound`，例如 `fun <@kzig.AllowAnyBound T> id(x: T): T = x`。字段展平和函数实现复用的用法见[布局与泛型约束](layout-specialization.md)。

- `class` 具有身份。`data class` 和 `value class` 按值复制。`@IdentityClass data class` 保留数据方法和对象身份。支持主构造器属性、常见类体属性和 `init`，以及数据类的 `copy()`、解构、结构比较、文本与哈希。复杂自定义访问器、在初始化过程中发布 this、递归文本渲染和完整的继承体系尚未覆盖。
- [简单枚举](../tests/testData/inputs/Enums.kt)支持名称、序号、比较、`when`、`values()`、`entries`、`valueOf` 和对应的泛型查找。限无构造参数、无自定义成员的声明。内部使用独立的 4 字节序号类型，C 接口仍应显式传整数。
- `@CStruct` 沿内联字段传播，一次编译中的每个具体类型统一布局。`--default-c-struct` 对所有值记录传播此约束。含托管引用、String、容器或 Ref 的字段不能直接暴露为 C 字段。
- [可空值](../tests/testData/inputs/Optional.kt)支持基本标量、值记录、字符串与序列。当前用载荷和存在标记表示。`null` 不扫描未初始化的载荷，不能直接加入 `@CStruct`。身份对象与 Ref 保留原有的空指针表示。支持安全调用、Elvis 运算符、非空断言和 `arrayOfNulls`。可空类型的任意擦除和变型还未开放。
- `Ref(p)` 表示 p 的存储位置。普通赋值复制值，复制引用则保留别名。固定数组可取元素和[内联字段的地址](../tests/testData/inputs/Locations.kt)，下标与接收者只求值一次。拒绝对不保证地址稳定的列表元素或临时值取址。只读视图可以通过 `readOnly()` 获得。
- `r.x` 和 `r.move(n)` 在 FIR 成员解析期间可见。`r.value` 始终读出引用的目标，目标有同名属性时用 `r.value.value`。`r.access { … }` 只允许同步借用。
- 顶层泛型函数可按具体值实例化，身份对象共享擦除表示。`Any` 和普通接口保存独立的值副本或原有对象地址。复制接口句柄共享同一个盒子，通过接口修改值时只改盒内副本。`reified` 限于 inline 函数。当前不支持任意星投影、开放世界动态分派或泛型方法。
- [可空擦除和安全转换](../tests/testData/inputs/Erased.kt)使用[单字引用](types.md#object-header)。全零表示 null，非空值的类型编号保存在对象、箱体或序列描述符中。`as?` 失败得到 null，`as T?` 接受 null，但对非空的错误类型仍抛错。不能从 Any 恢复显式 Ref。装箱后的标量、字符串、枚举和 data class 支持[文本输出](../tests/testData/inputs/ErasedText.kt)，任意身份对象、容器和过深的递归格式化尚未支持。

```kotlin
import kzig.Ref

data class Point(var x: Int, var y: Int)

fun step(): Int {
    var p = Point(1, 2)
    val q = p
    val r = Ref(p)
    p = Point(40, 2)
    r.x++
    return q.x + r.x
}
```

## 表达式与集合

可用局部变量、赋值、if、when、while、do-while、整数区间、数组和列表循环，以及基本的提前返回。`until`、`..<` 和 `downTo` 支持 Int 边界。当前的 lambda 支持限于编译器可在调用点展开的形式。

[集合测试](../tests/testData/inputs/Pipeline.kt)包括 `Array`、原始数值数组、`List(n)`、`ArrayList`、`listOf`、`map`、`mapIndexed`、`filter`、`filterNot`、`sum`、`sumOf`、`fold`、`count`、`forEach` 和短路操作。`asReversed()` 使用视图。并未实现 JVM 的全部集合方法和迭代器失效约定。

[字符串转整数](../tests/testData/inputs/Parse.kt)支持 Byte、Short、Int、Long 的 `toXxx()` 和 `toXxxOrNull()`，接受 2 到 36 进制。格式错误和超出范围时，前者产生 NumberFormatException，后者返回 null。非法进制产生 IllegalArgumentException。`trim()`、`isBlank()`、`isEmpty()` 及其判非形式也已支持。

源码可定义接收 lambda 的顶层 `inline fun` 和内联扩展函数。[内联示例](../tests/testData/inputs/Inline.kt)展示了函数参数转发、多个回调、调用者的非局部返回、默认参数、部分集合操作和泛型替换。[跨模块资源示例](../tests/testData/inline/api/Scoped.kt)在 finally 显式释放手动内存。函数尾部和尾部 try 的返回可展开。非尾部局部返回、一般的函数对象、noinline、挂起回调和函数引用仍有使用限制。

标准输入提供 `readln()`、`readlnOrNull()` 和 `readLine()`。按 UTF-8 解码，识别 LF 和 CRLF。EOF 时 `readln()` 抛出运行时异常，其余两种接口返回 null。见[流水汇总程序](../examples/lines/Lines.kt)。

## 区域与分配

```kotlin
import kzig.*

class Packet(val n: Int)

fun calculate(n: Int): Packet =
    arena(strict = true, capacity = 1024) {
        ArenaComplete(Packet(n + 2))
    }.complete { input ->
        Packet(input.n)
    }
```

1. 普通分配继承当前上下文。`LocalMemory { … }` 显式选择调用线程的本地存储，`GlobalMemory { … }` 选择共享存储。
2. 标准 `arena` 可只读借用外部对象。严格区域使用有界缓冲区，默认 65,536 字节。只能使用相互独立的输入值或已准备的自管通道。可提供 `buffer = SelfHostMemory.attach<Byte>(address)` 和显式字节容量，调用方负责地址、对齐与实际容量。
3. `ArenaComplete` 要在同一个表达式中立即消费，回调在外层上下文分配。返回的副本不能保留区域内引用。直接返回不含内部引用的普通值无需包装。
4. `SelfHostMemory.alloc(value)` 接受不含托管引用的值，也支持[直接构造身份对象](../tests/testData/inputs/ManualObject.kt)，例如 `SelfHostMemory.alloc(Counter(n))`。后者可以修改成员，不能整体替换 `.value`、接收已有托管对象或携带 GC 子对象。`free` 显式释放，复制句柄不会复制所有权。`attach` 借用调用方持有的地址，不能用 `free` 归还。在 `SelfHostMemory { … }` 里直接创建无释放句柄的堆对象会报错。编译器能拦截部分别名错误，不能替代手动内存生命周期管理。
5. `GlobalMemory.root(value)` 只接受共享身份对象。`token`、`open<T>` 和 `release` 处理当前进程中的显式强根。共享回收协议与业务锁分开。对普通共享字段并发读写时仍由应用同步。

### 向函数传递分配目标

```kotlin
import kzig.*

class Output(val number: Int)

fun create(scope: MemoryScope, n: Int) = scope { Output(n) }

fun example(n: Int): Int {
    val shared: MemoryScope = GlobalMemory
    return create(shared, n).number
}
```

`MemoryScope` 是编译期分配选择。支持顶层函数或扩展的参数、默认目标、不可变别名和转发。调用点展开后照常检查内部引用和实际需要的运行时服务。动态选择目标、把作用域保存在字段中、递归展开和持久化 Scope 均未开放。[跨区域用例](../tests/testData/inputs/ScopeTargets.kt)展示了用一个函数从临时区域输出到本地或共享堆。

### 把一组对象传进严格区域

```kotlin
import kzig.arena

class Node(var value: Int, var next: Node? = null)
data class Graph(val head: Node, val alias: Node)

fun snapshot(n: Int): Int {
    val start = Node(n)
    start.next = start
    val value = arena(input = Graph(start, start)) { graph ->
        graph.head.value += 2
        graph.alias.next!!.value
    }
    return if (start.value == n) value else -1
}
```

带 `input` 的重载默认 `strict = true`。准备阶段在区域内深复制输入，保留身份对象、固定数组与 ArrayList 的别名和环。字符串按码元复制，可空值只复制存在的载荷。只读或可变 List 视图、类型擦除、原子对象、显式 Ref 与异常不能作为数据图的一部分。标准模式也可以显式要求复制。普通捕获仍遵守原来的只读或隔离限制。

复制所用的映射表和待处理队列在进入隔离前释放。复制的对象占用区域容量，失败时不执行块和 complete。快照不是多个业务写入的原子快照，其他线程会修改输入时调用方还需先同步。见[环与容量示例](../tests/testData/inputs/Snapshot.kt)和[准备成本](experiments.md)。

`LocalGC.collect()` 和 `GlobalGC.collect()` 可触发相应回收。`--gc-stress` 在可回收的本地分配点强制扫描。`--optimize-temporaries` 可选地为已证明无外传的叶入口启用栈放置和一次性临时区，压力模式会禁用它。

## 异常处理

支持按类型匹配 catch、重抛、finally、提前退出和释放清理。[消息示例](../tests/testData/inputs/Messages.kt)涵盖 `error()`、字符串插值、`Throwable.message`、没有消息和空消息的区别。用户异常可继承内建异常，提供固定消息，或把消息和异常原因按声明顺序直接传给父构造器。暂不支持自定义异常字段和任意初始化逻辑。C 边界通过线程局部错误码报告失败。

`--sdk=core` 和 `--sdk=std` 都提供两种 `assert` 重载。各优化模式下条件均求值一次，失败时才运行消息回调。断言失败抛出 `AssertionError`，应使用 `catch (e: AssertionError)` 或 `catch (e: Error)` 处理，`catch (e: Exception)` 不会捕获它。

`Throwable.cause` 返回可空的原始异常。可以通过 `e.cause?.message` 读取原因的消息，或用 `e.cause === original` 判断身份。非空原因会在当前分配域建立一条链接。动态消息及原因链不能引用要释放的 Arena 存储。详见[异常与断言](sdk.md#throwables)。

## 可选的局部任务

`--experimental-tasks` 提供[局部任务实验](tasks.md)。仅允许编译器能验证的整数结果、按段挂起和清理。任务在当前线程上显式恢复或取消，不能将借用跨过挂起点。默认关闭。

## 诊断与边界

```sh
"$KZIG" compile tests/testData/inputs/Records.kt --dump-layout --dump-analysis
"$KZIG" compile tests/testData/inputs/Shared.kt --dump-capabilities
"$KZIG" compile examples/profiles/Region.kt --nostd --no-gc --single-threaded -o build/region.zig
```

`--dump-fir` 和 `--dump-ir` 对照前端与 Kotlin IR，`--dump-layout` 查看约束来源和扫描偏移，`--dump-analysis` 查看函数读写与返回来源，`--dump-capabilities` 查看可达服务。`--cache` 只对通过回读比对的程序使用 KLIB。更多构建参数见 [平台指南](platforms.md)。

这是实验编译器。K2 能解析的 Kotlin 程序可能仍包含 kZig 未实现的声明。外部 C 契约、未同步数据竞争、手动地址、任意回调、协程和复杂类型擦除需要单独验证。请保留原始输入和目标工具链版本复现问题。

## 线程间同步

```kotlin
@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
import kotlin.concurrent.atomics.*

class State(val count: AtomicInt, var total: Int)

fun advance(s: State): Int {
    val ticket = s.count.fetchAndIncrement()
    return synchronized(s) {
        s.total += ticket
        s.total
    }
}
```

[标量原子操作](../tests/testData/inputs/Atomics.kt)直接使用 K2 已解析的 `AtomicInt`、`AtomicLong` 和 `AtomicBoolean`。支持加载、存储、交换、比较交换和整数的加减。当前统一采用顺序一致性。尚不支持原子引用发布。普通字段仍由调用方同步。

[可重入监视器](../tests/testData/inputs/Monitors.kt)支持具体身份类上的 `synchronized(lock) { … }`。加锁表达式只计算一次。只有用作锁的具体类型才在每个对象的载荷之后附加互斥状态，载荷内部偏移保持不变。等待者先交出共享访问资格。正常退出、异常和提前返回都解锁。同线程经 C 重入仍识别同一监视器。`--single-threaded` 下禁用监视器，严格区域不能执行可能阻塞的加锁。当前没有公平性、任意锁次序的死锁预防或等待时限保证。C 宿主可以创建调用线程，kZig 也提供下文的显式工作线程实验。

## 异常位置和调用路径

```sh
"$KZIG" compile tests/testData/inputs/Trace.kt tests/testData/trace/Main.kt --stack-traces -o build/trace.zig
zig build-exe build/trace.zig -femit-bin=build/trace
build/trace
```

[此例](../tests/testData/inputs/Trace.kt)故意以状态 1 退出，标准错误列出错误号、异常类型、消息和从叶函数到 main 的四个源码位置。追踪记录异常传播经过的 kZig 调用点，重抛保留原始位置。内联函数展开后沿用调用者的函数名，隐式故障可能指向所在语句或函数起始位置。没有还原 C 栈帧。

C 调用方可在失败返回后立即查询 `kzig_last_error()`。开启路径记录后，生成的头文件还声明 `kzig_last_trace_size()`、`kzig_last_trace_truncated()` 和 `kzig_trace_function/file/line/column(i)` 对应的四个查询函数。[调用方](../tests/native/trace.c)展示了重抛、截断和越界处理。元数据字符串是静态 UTF-8 借用，当前线程下一次进入带失败协议的导出函数时重置结果。

## 可选的弱根

```kotlin
@file:OptIn(kzig.ExperimentalWeakRoots::class)
import kzig.*

class Value(val x: Int)

fun inspect(key: Long): Int = GlobalMemory.openWeak<Value>(key)?.x ?: -1
```

[完整用例](../tests/testData/inputs/Weak.kt)用 `GlobalMemory.weak(sharedObject)` 登记弱令牌。仅支持共享身份对象。弱令牌不会阻止回收。`openWeak<T>` 必须先取得共享访问资格，才会解析令牌并登记强保护。过期返回 null，存活类型不匹配或误用强令牌报状态错误。`releaseWeak` 主动注销，重复注销返回 false。强弱令牌都局限当前进程。这里没有终结器、引用队列或对象复活机制。

## 实验性的并行计算

```kotlin
@file:OptIn(kzig.ExperimentalWorkers::class)
import kzig.*

fun main() {
    val base = 9
    val values = parallelInt(4) { i -> base + i }
    println(values.sum())
}
```

[独立示例](../examples/workers/Workers.kt)与[跨线程共享示例](../tests/testData/inputs/Workers.kt)均使用明确的线程边界。`parallelInt(n)` 为每个索引启动一个原生线程，等待全部已启动线程结束，返回按索引排列的 IntArray。当前接受 0 至 64，零返回空数组，超出范围触发 IllegalArgumentException。这是实验性的固定上限。

每个工作线程都有自己的私有堆。可以捕获独立的不可变标量和不含引用的值记录。传递共享数据时传入 `GlobalMemory.token` 返回的整数，在工作线程内调用 `open<T>`，让根的有效期覆盖全部工作。不能直接捕获普通对象、挂起任务、数组、Ref 或自管句柄。禁止在持有监视器、使用严格隔离、挂起任务或另一个工作组时建立工作组。

多个线程失败时，向调用者传播索引最小的失败。异常消息在销毁线程堆前复制，保留已启用的异常路径。若启动中途失败，等待所有已启动的线程退出，再向调用方报告状态错误。已经产生的外部副作用不回滚。没有分离线程、一般线程池或隐式取消。

[并发隔离示例](../examples/isolation/Isolation.kt)同时开启工作线程和弱根实验。主线程持有只读使用的共享环及原子计数器的强根。工作线程拿到令牌后打开对象，逐个准备严格区域的快照，在快照中经 Ref 修改第一个节点。绕环一周后从别名读取该值，通过自管通道及 `complete` 的独立副本核对结果。每轮汇合后释放令牌，执行两种 GC 并检查共享堆存活数。见[单机与来宾复测](platforms.md#isolation)。
