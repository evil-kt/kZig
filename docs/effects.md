# 函数效果与编译期约束

kZig 从函数体、调用关系和内存来源推导每个函数可能发生的行为。开发者可以用注解限制这些行为。**注解只增加编译器必须验证的条件。** 加注解不会清空推导结果、改变默认分配位置，或在 Zig 中插入运行时检查。

目前有五条可组合的约束，均由 `kzig` 包提供。普通函数、成员函数、接口方法、泛型和内联函数沿用 Kotlin 的注解语法。多条注解同时生效，编译器逐条验证。

| 约束 | 允许 | 编译错误 |
|---|---|---|
| `@NoAlloc` | 固定栈槽、按值复制、静态常量、读取已有存储 | 可能请求动态存储，包括 Arena、自管内存和运行时显式申请的临时缓冲 |
| `@NoGcAlloc` | 上述行为、Arena 内分配、显式自管分配、非 GC 临时缓冲 | 可能在 LocalMemory 或 GlobalMemory 的托管堆中分配 |
| `@NoThrow` | 内部抛出并完整处理异常 | 可能有 kZig 异常离开函数，包括隐式失败 |
| `@NoBlock` | 纯计算、原子操作、普通内存域切换、同步执行的非阻塞回调 | 同步标准输入输出、获取监视器、等待工作线程、显式请求 GC 收集 |
| `@NoShared` | 访问线程私有、Arena、自管内存，传递已保活且没有解引用的对象 | 进入 GlobalMemory、操作全局根和 GlobalGC、通过共享来源读写或分配 |

没有注解的函数照常推导，它们也能把调用条件传递到更上层。分配与[逃逸等级](memory.md#escape)独立。一个只创建临时数组并返回数字的函数可以没有逃逸，同时仍有分配。

## 一个函数，两个调用点

```kotlin
import kzig.*

@NoAlloc
fun inc(n: Int) = n + 1

@NoGcAlloc
fun create(n: Int) = IntArray(n) { inc(it) }

fun forward(n: Int) = create(n)

@CExport
fun sumInArena(n: Int): Int = arena(strict = true, capacity = 1024) {
    forward(n).fold(0) { sum, item -> sum + item }
}
```

`create` 从调用者继承当前分配器。检查定义时，编译器已经知道它创建数组，尚不知道数组用哪块内存。`forward` 继承了这个条件。`sumInArena` 在 Arena 内调用 `forward`，因此这里满足 `@NoGcAlloc`。标准 Arena 和严格 Arena 都可以满足这条分配约束，二者另有各自的访问规则。

在同一文件增加下面这个导出，编译即失败。另一个合法的调用点不能抵消此次违规。

```kotlin
@CExport
fun bad(n: Int) = forward(n).size
```

```text
violated @NoGcAlloc on create (allocation in LOCAL): bad -> forward -> create -> array storage
```

诊断以使条件失败的位置为主，附带注解、传递调用和分配位置。若直接将 `create` 标为 `@NoAlloc`，单凭函数体即可判定违规，即使没有任何调用也会报错。

## 异常边界

```kotlin
import kzig.*

@NoThrow @NoBlock @NoShared @NoAlloc
fun quotient(n: Int): Int =
    try { 60 / n } catch (e: ArithmeticException) { -9 }
```

整数除法可能抛出 `ArithmeticException`。`quotient` 在自己的边界内处理了这个异常，因此 `@NoThrow` 成立。调用者在外层包一层 `try` 只能保护调用者自己。给内联函数加的约束也在跨出该函数体时检查，展开不会取消这个边界。

- 按实际可能抛出的类型，依次选择首个匹配的 `catch`，包含源程序定义的异常子类。处理分支重新抛出的异常交给外层。没有匹配来源的处理分支不贡献效果。
- `finally` 始终独立检查。它无条件返回或抛出时会替换原先等待传出的异常。条件返回时，仍要检查原异常可能离开的路径。
- 隐式失败包括整数除零、数组或字符串越界、`!!`、强制转换、数字解析、分配失败、根句柄失效和工作线程失败等。`OutOfMemoryError` 属于 `Error`，仅捕获 `Exception` 无法处理它。普通局部借用不会触发全局根的版本检查。
- `@NoThrow` 对外保证没有异常离开。函数内部仍可使用异常表示和恢复路径，`--no-exceptions` 会另行检查可达程序是否需要这些运行时能力。平台崩溃、非法原始地址和 Zig trap 不属于可捕获的 kZig 异常。

## 等待与共享内存

`@NoBlock` 检查可能显式等待的操作。`synchronized` 即使本次没有锁竞争也可能等待。`parallelInt` 要在返回前等待工作线程。`LocalGC.collect()`、`GlobalGC.collect()` 与同步标准输入输出也受限。捕获它们可能抛出的异常不会消除等待。普通读写、非等待的原子操作和线程内的任务切换仍须检查实际执行的代码。

`@NoBlock` 的范围不含调度抢占、缺页、分配器内部同步、隐式 GC 协调或硬件延迟。它不保证无 STW、无锁算法或执行时间上限。严格 Arena 的隔离条件仍然单独生效。

```kotlin
import kzig.*

class Cell(val n: Int)

@NoShared
fun read(cell: Cell) = cell.n

fun wrapper(cell: Cell) = read(cell)

@CExport
fun local(n: Int) = wrapper(Cell(n))
```

`read` 确实会解引用参数。`wrapper` 把这个条件传给调用者，`local` 传入线程私有对象，检查通过。只将对象原样返回、没有读取其内容的函数无需这项条件。若再加入下面的入口，编译器会定位到它对 `wrapper` 的调用。

```kotlin
@CExport
fun shared(n: Int) = wrapper(GlobalMemory { Cell(n) })
```

```text
violated @NoShared on read (access to GLOBAL storage): shared -> wrapper -> read -> field read n
```

`@NoShared` 同样检查显式 `Ref`、隐式对象引用、集合视图、原子接收者以及当前分配器。反向列表与协变视图需要追溯底层集合。`SelfHostMemory` 由调用者自行管理，这条约束不证明自管地址只被一个线程访问，也不提供数据竞争保护。

## 检查过程

1. 前端按解析后的注解符号收集限制。其他包下的同名注解没有效果。接口方法的限制同时适用于每个具体实现。
2. 逃逸和来源分析先确定返回关系、存储来源和需要提升的局部借用。效果分析据此收集操作，沿调用图传播到稳定。递归与虚调用覆盖所有可能目标。内联实参、默认参数和 `vararg` 数组的求值归调用者，展开后的函数体及其实际执行的回调受内联函数约束。
3. 在可选的栈放置优化和不可达函数裁剪前检查限制。已确定的违规在定义处失败。依赖调用上下文的条件逐层代入，直到满足、发现违规或缺少证明所需的信息。
4. `main` 和 C 导出默认进入 LocalMemory。仅编译一组没有导出的源码时，以没有调用者的函数为默认入口。没有入口的递归环不能自行证明分配器来源。

| 推导结果 | `@NoAlloc` | `@NoGcAlloc` |
|---|---|---|
| 没有分配 | 满足 | 满足 |
| `LOCAL`、`GLOBAL` | 违规 | 违规 |
| `REGION`、`MANUAL`、`HOST` | 违规 | 满足 |
| `CURRENT` | 违规 | 代入调用处的当前分配器 |
| `PARAMETER(i)` | 违规 | 代入第 i 个参数的底层存储来源 |
| `CONTENTS(i)` | 违规 | 代入经第 i 个参数的字段或元素可达的存储来源 |
| `UNKNOWN` | 无法证明 | 无法证明 |

`CURRENT` 代表继承的分配器。参数从零开始计数，包含实际传递的接收者。例如 `xs.add(value)` 可能扩容，使用 `xs` 的底层分配器。`xs[0].add(value)` 使用第一个元素的分配器。假设外层列表在 Arena 中，内层列表在 GlobalMemory 中，只有对内层列表的扩容违反 `@NoGcAlloc`。检查时会跟踪参数转发、重排、返回对象持有的存储及别名。具体字段或下标无法区分时合并可能来源。

`SATISFIED` 表示满足约束。`VIOLATED` 立即产生 `violated` 编译错误。`UNRESOLVED` 可以带到调用点。需要生成的代码仍无法证明时，编译器报 `cannot prove`。例如外部 C 函数没有可检查的函数体，`@NoEscape` 和 `@Isolated` 都无法作为这五条约束的证明。直接给 `external fun` 加注解或在调用外包裹 `catch (Throwable)` 也无法取得证明。

## 怎样查看结果

`--dump-analysis` 和 `--emit-index` 分开输出推导结果、约束和调用条件。第一个示例的分配分析如下。

| 函数 | `effects.allocations` | `constraints` | `requiresNonGc` |
|---|---|---|---|
| `inc` | 空 | `NoAlloc` | 空 |
| `create` | `CURRENT` | `NoGcAlloc` | `CURRENT` |
| `forward` | `CURRENT` | 空 | `CURRENT` |
| `sumInArena` | `REGION` | 空 | 空 |

`requiresNonGc` 描述函数对调用者的要求。合法编译中，中间函数仍可保留这项信息。最终入口已满足所有条件。具体的分配事实可以比约束更精确，例如没有分配的函数即使只写了 `@NoGcAlloc`，推导结果也依然为空。

| 分析索引中的其他字段 | 含义 |
|---|---|
| `effects.escapingExceptions` | 可能离开当前边界的异常类型，包括尚待调用处消解的根失效风险 |
| `effects.mayBlock` | 可能显式等待，或有无法验证的外部调用 |
| `effects.sharedAccesses` | 可能涉及共享堆的存储来源，包括继承而来的分配器和参数 |
| `effects.unverifiedEffects` | 存在无法检查的外部函数体，不能仅凭空的异常列表推断安全 |
| `requiresNonShared` | 调用点必须证明相关存储不来自共享堆 |
| `requiresNonRoot` | 调用点必须排除可能失效的全局根句柄，或由函数内部处理这个异常 |

`maySuspend` 与 `mayShare` 继续供原有的逃逸与隔离分析使用。普通 Arena 操作可以带有 `maySuspend`，但不一定会显式等待。只通过参数读取字段的函数可以没有固定的共享访问，`sharedAccesses` 仍会记录要在调用点验证的参数。外层是普通借用时，`requiresNonRoot` 也会单独追踪它所包含的根句柄。

## 检查边界

- 以 kZig IR 中可能执行的分配操作为准。身份对象、装箱、数组、集合复制和扩容、字符串构造、借用提升、根描述符、输入快照等都参与检查。`arena { … }.complete { … }` 的回调在外层分配环境中检查。
- 对静态布尔字面量排除确定不执行的分支。对其余分支、可能扩容的操作以及可能使用外部缓冲的输出操作采用保守结果。当前不根据运行时容量、输入大小或可选优化承诺无分配。
- 没有实例的模板先检查可直接判定的构造、数组工厂、集合物化、具体类型返回时的装箱、可变参数、显式内存域和已知调用等。依赖类型、回调和具体展开方式的操作在实例化后检查。没有实例时不会把预检查结果当成无分配证明。
- `@NoGcAlloc` 仍允许读取托管对象、触发显式收集以及其他有效果的操作。它不保证隔离、无暂停、无异常或无阻塞。`--no-gc` 另行检查整个可达程序的运行时需求。`@NoAlloc` 的检查范围也不包含调用前的进程启动、操作系统内部和 GC 自身维护元数据的开销。

实现见[调用图与约束检查](../compiler/analysis/src/main/kotlin/org/kzig/analysis/FunctionConstraints.kt)、[隐式异常](../compiler/analysis/src/main/kotlin/org/kzig/analysis/ImplicitFailures.kt)和[模板检查](../compiler/lowering/src/main/kotlin/org/kzig/lowering/TemplateConstraints.kt)。[分配测试](../compiler/driver/src/test/kotlin/org/kzig/driver/AllocationConstraintsTest.kt)和[函数约束测试](../compiler/driver/src/test/kotlin/org/kzig/driver/FunctionConstraintsTest.kt)覆盖正反例、诊断和缓存回读，[Core 原生测试](../tests/sdk/limits.py)验证固定容量下的集合操作。
