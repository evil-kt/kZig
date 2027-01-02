# 在 Kotlin 中保留 Zig 原生类型

同一份 Zig 文件可以通过两个包访问。用 `import zig.stats.*` 时，kZig 按[常规互操作规则](zig-interop.md)借用 Kotlin 数组、复制返回的切片、转换字符串和异常。用 `import zig.native.stats.*` 时，K2 检查原生签名，后端发出固定长度数组、裸指针、切片、错误联合或函数指针。类型和便捷别名由 `import zig.types.*` 引入。可以用 Kotlin 的 `as` 给同名导入起别名。

## 运行示例

[stats.zig](../examples/zig-projections/stats.zig) 接受固定长度数组和指向计数器的指针。

```zig
pub const Failure = error{ Empty, Negative };
pub fn add(values: [3]i32, output: *i32) Failure!i32 {
    var sum: i32 = 0;
    for (values) |n| {
        if (n < 0) return error.Negative;
        sum +%= n;
    }
    if (sum == 0) return error.Empty;
    output.* +%= sum;
    return output.*;
}
```

[Kotlin 代码](../examples/zig-projections/Main.kt)可以提前检查长度，并分别处理两种错误。

```kotlin
import zig.native.stats.*
import zig.types.*

fun main() {
    val output: Ptr<Int> = counter()
    val values: ZigArray<Int, N3> = zigArrayOf(10, 12, 20)
    val result: ZigResult<Int, Failure> = add(values, output)
    println(result.getOrDefault(0))
}
```

在仓库根目录构建安装版 CLI，并按[原生构建说明](direct.md)准备工具链。执行下面的命令会输出 `42`、`-2`、`42`。第二次调用传入了负数，计数器保持不变。

```sh
./gradlew :tools:cli:installDist
KZIG="$PWD/tools/cli/build/install/kzig/bin/kzig"
"$KZIG" build-exe examples/zig-projections -o build/stats
build/stats
```

## 类型对照

| Zig 声明 | Kotlin 原生视图 | 使用方式 |
|---|---|---|
| `[3]i32` | `ZigArray<Int, N3>` | 按值复制，支持嵌入结构体 |
| `*i32` | `ZigPtr<Int, ZigSingleMutable>` 或 `Ptr<Int>` | 通过 `p.value` 读写 |
| `*const i32` | `ConstPtr<Int>` | 只能读取，`p.asConst()` 可缩小写权限 |
| `?*i32`、`**i32` | `Ptr<Int>?`、`Ptr<Ptr<Int>>` | 保留可空性和指针层数 |
| `[*]u8`、`[*]const u8` | `ManyPtr<UByte>`、`ConstManyPtr<UByte>` | 原生索引，调用方负责边界 |
| `[*c]i32` | `CPtr<Int>` | 使用 `isNull` 检查零地址 |
| `*[3]i32` | `Ptr<ZigArray<Int, N3>>` | 指向整条数组 |
| `*align(16) i32` | `AlignedPtr<Int, N16>` | 编译期对齐 |
| `[]u8`、`[]const u8` | `Slice<UByte>`、`ConstSlice<UByte>` | 指针与长度，按字节访问 |
| `[:0]const u8` | `SentinelSlice<UByte, N0, ReadOnly>` | 保留零哨兵，`len` 不计哨兵 |
| `[*:0]const u8` | `ZigPtr<UByte, ZigSentinel<N0, ZigManyConst>>` | 保留多元素指针和哨兵 |
| `u24`、`i128`、`f16` | `ZigUInt<N24>`、`ZigInt<N128>`、`ZigFloat<N16>` | `zigUInt<N24>(1uL)`、`zigInt<N128>(-1L)`、`zigFloat<N16>(1.5)` |
| `Failure!i32` | `ZigResult<Int, Failure>` | 显式处理错误，无需启用 Kotlin 异常 |
| `*const fn(i32) i32` | `ZigFunction<(Int) -> Int>` | 可传顶层函数引用或同步捕获闭包 |
| `ZigClosure(fn (i32) i32)` | `ZigClosure<(Int) -> Int>` | 可持久保存、跨线程调用，持有者负责释放 |
| `*const fn(i32) callconv(.c) i32` | `ZigCFunction<(Int) -> Int>` | 可传 `zigCFunction(::f)` 引用的 `@CExport` 函数或同步闭包 |

### 长度、布局和数值

编译器根据签名和 Kotlin 源码生成 `N0`、`N3` 等 `ZigLength` 标记。标记不占用运行时存储。用 `zigArrayOf<T, N3>(a, b, c)` 或给目标变量标注完整类型。元素数不对、常量下标越界、传入长度不同的数组都会触发编译诊断。动态下标和切片索引采用 Kotlin 越界异常，原生多元素指针没有长度检查。

`pub fn size(comptime N: usize, a: [N]i32) usize` 可以通过 `size(a)` 调用。K2 从数组的第二个类型参数推导 N。Kotlin 也可以定义 `fun <N : ZigLength> sizeOfArray(a: ZigArray<Int, N>) = a.size`。嵌套定长数组逐层保留长度。内嵌标量数组在 C 头文件里生成相应的数组字段。

`zigType<T>()` 产生编译期类型值，通过 `.size` 和 `.alignment` 查询 Zig 的实际布局。也可以使用 `zigSizeOf<T>()` 和 `zigAlignOf<T>()`。数值投影支持加、减、乘以及到常用 Kotlin 数值的转换。整数运算和窄化保留低位，非标准位宽的完整算术 API 尚未覆盖。

### 指针与内存

`Ptr<T>` 由 kZig 检查类型和读写权限，目标表示直接是 Zig 的 `*T`。没有附加的 GC 标记或运行时包装。普通切片直接保留 Zig 的地址和长度。使用 `ZigAligned`、`ZigSentinel`、`ZigVolatile`、`ZigAllowZero`、`ZigAddressSpace` 可以表达复合指针属性。地址空间名称和对齐限制仍由目标 Zig 编译器检查。当前哨兵和长度标记使用非负、可用 Kotlin Int 表示的整数。

**原生地址的有效期由接口双方负责。** kZig 不会自动延长 Zig 局部变量的生命期，也不接管外部分配器的释放责任。原生函数不得返回已失效的指针或切片。仅在确认地址可解引用时读写，包括零地址、多元素指针和非活动联合体字段。

`kzig.Ref<T>` 继续保留原有的所有者和生命周期信息。用 `bump(zigPtr(Ref(n)))` 或 `read(zigSlice(bytes).asConst())` 临时借用。编译器只允许将这种借用直接传给同步 Zig 调用，且返回类型不能携带借出地址。原始对象在调用期间保持可达。被调 Zig 代码不得保存、异步使用或释放借入的地址。

`@CExport` 和 C 的 `external fun` 支持布局明确的原生指针、可空指针、多级指针及指向 `@CStruct` 值的指针。带额外对齐、哨兵或地址空间要求的指针不能直接放进 C 签名。C ABI 的实际指针往返测试见 [Ptr.kt](../tests/native/zig-abi/Ptr.kt) 和 [check.c](../tests/native/zig-abi/check.c)。

### 错误和联合体

具名 Zig 错误集合生成实现 `ZigError` 的 Kotlin 枚举。非泛型函数的显式匿名错误集合按函数名投影，例如 `checkedNumber` 的 `error{Invalid, Large}` 生成 `ZigCheckedNumberError`。推导的 `!T` 和 `anyerror!T` 使用开放的 `ZigError`，可调用 `errorName()` 取得原生只读字节切片。后端直接保留 Zig 错误联合。

- 用 `isOk`、`isFailure`、`isError(e)`、`errorOrNull()`、`getOrDefault(v)` 和 `getOrElse { e -> ... }` 查询或恢复。用 `zigOk`、`zigErr` 构造结果。只有显式调用 `getOrThrow()` 才把这个错误转换为 Kotlin 的 `IllegalStateException`。Zig 的 panic 和 trap 不属于错误联合。
- `union(enum)` 和普通 `union` 保留 Zig 类型身份。生成的 Kotlin 类实现 `ZigUnion<T>`，可使用 `Payload.number(42)` 构造。带标签联合体可用 `isNumber` 和 `asNumber()`，读取错误分支会抛出 `IllegalStateException`。无标签联合体只能由调用者确认活动字段后使用 `unsafeNumber()`。
- 按字段转换的结构体、以 `rawValue` 处理非穷尽枚举等需求仍可使用常规视图。两种视图的类型身份不同，不能隐式互换。

## 同步捕获闭包

[回调示例](../tests/native/zig-closures/Main.kt)中的 `once` 和 `twice` 都接收 Zig 的 `*const fn (i32) i32`。Kotlin 可直接捕获局部变量和对象。

```kotlin
var total = 0
val cb = zigFunction { n: Int ->
    total += n
    total
}
val first = twice(cb, 10)  // 20
val second = once(cb, 22)  // 42
```

捕获环境包含指向外层变量的指针。调用期间，编译器把它绑定到当前线程，返回时恢复上一层绑定。递归和嵌套调用各自保留自己的环境。捕获对象由外层 GC 根保护。可以用 `val` 复用同一个闭包，也可以在 Kotlin 里直接执行 `cb(1)`。C 调用约定使用 `zigCFunction { n: Int -> n + delta }`，目前支持零至八个参数。

**通过 `zigFunction` 和 `zigCFunction` 传递的捕获闭包仅用于同一线程的同步调用。** Kotlin 不能返回它或把它放进对象。Zig 不得保存该回调、交给其他线程或在调用结束后使用。裸函数指针不携带环境标识，运行时无法区分同一代码位置的过期副本和新绑定。需要持久回调时请使用下节的 `ZigClosure`。

带捕获且返回标量或 `Unit` 的闭包可以分配对象或抛出 Kotlin 异常。发生异常时，适配器保存异常，向 Zig 暂时返回零、`false` 或 `void`，等 Zig 返回后继续 Kotlin 的异常处理。Zig 在此期间的副作用会保留。要求立即停止的 Zig 算法应使用显式的失败信号。无捕获的裸函数引用仍要求原生签名能够直接调用。

## 可跨线程调用的 ZigClosure

[完整示例](../examples/zig-closure)中，Kotlin 创建一个计数器，Zig 保存回调，在注册函数已经返回后从工作线程调用它。执行以下命令输出 `42`。

```sh
"$KZIG" build-exe examples/zig-closure --sdk=std --gc-stress -o build/dispatch
build/dispatch
```

Kotlin 的 `zigClosure` 返回一个拥有独立 GC 根的值。参数支持 Kotlin 基础标量，返回值还可以是 `Unit`。函数可返回闭包，也可把它放入 Kotlin 对象字段。下面的 `finally` 释放创建者持有的那份引用。

```kotlin
import zig.native.events.*
import zig.types.*

fun install(seed: Int) {
    var count = seed
    val listener = zigClosure { n: Int ->
        count += n
        count
    }
    try {
        register(listener).getOrThrow()
    } finally {
        listener.release()
    }
}
```

同一次混合编译中，[Zig 模块](../examples/zig-closure/events.zig)通过 `@import("kotlin").ZigClosure` 声明形参。在单独使用生成的库时，用 `@import("lib.zig").ZigClosure`。普通赋值只复制令牌，保存或交给其他线程前，调用 `retain()` 取得独立所有权。

```zig
const ZigClosure = @import("kotlin").ZigClosure;
var pending: ?ZigClosure(fn (i32) i32) = null;

pub fn register(cb: ZigClosure(fn (i32) i32)) !void {
    if (pending != null) return error.AlreadyRegistered;
    pending = try cb.retain();
}
```

Zig 调用零参数和单参数闭包时可写 `try cb.invoke()` 或 `try cb.invoke(2)`。多参数调用使用元组，例如 `try cb.invoke(.{ 20, 22 })`。所有签名也都支持 `call(args)`，其中 `args` 为参数元组。Kotlin 可直接执行 `cb(2)`。每份所有权都应在使用结束后调用一次 `release()`，包括存入对象字段的闭包。Kotlin 侧对已释放的闭包调用、保留或再次释放会触发 `IllegalStateException`。

### 捕获环境的生命周期

- 只读标量按值保存。同一个可写标量变量由外层代码和各个闭包共用一份共享存储，每次执行工厂函数各自创建新存储。
- 私有堆中的对象、数组和字符串在创建时按闭包复制到共享堆。一次捕获会保留对象图里的别名和循环。修改这份副本不会改动原来的私有对象。需要保留对象身份时，可预先用 `GlobalMemory { ... }` 创建共享对象。由托管入口传入的共享对象也会保留身份。
- 不允许把栈借用、`Ref`、裸指针、切片或无法安全遍历的数据图放入持久捕获环境。编译器也会拒绝把私有对象写回共享捕获对象。
- 闭包使用版本化令牌和只读操作表，适用于本程序内的 Zig 调用。它不能作为裸函数指针传给 C。需要运行时和 GC。

## 编译期类型计算

简单声明由签名扫描器在 JVM 内处理。遇到计算型别名、类型工厂或依赖表达式时，原生视图在 K2 检查之前调用本机 Zig 0.17.1，按编译目标、CPU 和优化配置求值，并通过 [`@typeInfo` 遍历类型](../compiler/frontend/src/main/resources/kzig/TypeGraph.zig)。这个步骤只做编译分析，不执行目标程序。可用 `ZIG` 指定可执行文件，或设置 `KZIG_TOOLCHAIN_HOME` 使用已准备的工具链。使用这些类型时，`kzig compile` 和编译器 API 也需要 Zig。

[类型计算示例](../tests/native/zig-comptime/shapes.zig)在循环中计算数组长度，用 `@Int` 构建位宽，并用 `@FieldType` 从返回结构体提取数组类型。[Kotlin 调用方](../tests/native/zig-comptime/Main.kt)可以同时使用具体别名和泛型工厂。

```kotlin
val a: Block = zigArrayOf(10, 5, 7, 20)
val p: Quad = create(a)
println(p.data[2])                          // 7
val full: Packet<Int, N3> = fill<Int, N3>(42)
println(last(full))                         // 42
val longer: ZigArray<Int, N5> = grow<Int, N2>(42)
println(zigSizeOf<Packet<Int, N2>>() == zigSizeOf<Quad>())  // true
```

- 已具体化的类型可以使用任意合法的 Zig 编译期逻辑，包括条件、循环、反射和类型生成。结构体、枚举、联合体和错误集合保留 Zig 的类型身份。已有投影无法表达的运行时值（例如向量）使用独立的封装类型，可以透传和查询布局。
- 类型参数和非负整数参数可写作 `Packet<Int, N3>`。这类泛型工厂保留实际的 Zig 调用，支持传递和查询布局。需要访问计算出来的字段时，在 Zig 中公开具体别名，例如 `pub const Quad = Packet(i32, 2);`。
- 普通泛型仍支持类型推导。签名本身需要执行 Zig 表达式时，请直接写明具体参数，例如 `grow<Int, N2>(42)`。当前自动收集的实参包括基本类型、本模块具名类型和 `N` 标记。复杂嵌套实参、布尔值、枚举、字符串等可在 Zig 中用 `pub const` 或具体函数固定。Kotlin 的类型检查仍需要编译期可确定的接口。

## Zig 调用 Kotlin

[双向示例](../examples/zig-native)使用 `const app = @import("kotlin.demo.math");` 访问 Kotlin 包。运行 `kzig build-exe examples/zig-native -o build/roundtrip` 后执行 `build/roundtrip`，输出 `42`。同一编译任务中，编译器把 Zig 的包导入解析到应用根模块，并保留相应 Kotlin 函数作为入口。

单独发布 Zig 源码时，可以使用 `kzig compile Math.kt --zig-export acme.math -o build/lib.zig`。独立 Zig 程序通过 `const math = @import("lib.zig").kotlin.acme.math;` 使用该包。存在配套的 `kzig_import_*.zig` 时请一起保留。

反向入口选择主源码模块中指定包的公开声明。Kotlin 可以继续使用主构造函数、次构造函数、重载方法、属性和泛型。编译器根据 K2 解析后的符号生成 Zig 接口，调用方无需编写 Kotlin 转发函数或声明 C 符号。

### 构造对象和访问成员

[完整示例](../examples/zig-kotlin)可以直接用 `kzig build-exe examples/zig-kotlin --sdk=std -o build/counter` 构建。运行 `build/counter` 输出 `42`。

```kotlin
package demo.math
import kzig.AllowAnyBound

class Counter(var value: Int) {
    fun increment() { value++ }
}

class Box<@AllowAnyBound T>(val item: T)
```

同工程的 [bridge.zig](../examples/zig-kotlin/bridge.zig) 可以按包名导入。单独发布时将第一行换成 `const math = @import("lib.zig").kotlin.demo.math;`。

```zig
const math = @import("kotlin.demo.math");

pub fn runCounter() !i32 {
    const counter = try math.Counter.init(40);
    defer counter.release() catch @trap();
    try counter.increment();
    try counter.setValue(try counter.getValue() + 1);

    const box = try math.Box(i32).init(try counter.getValue());
    defer box.release() catch @trap();
    return box.getItem();
}
```

| Kotlin 声明 | Zig 写法 |
|---|---|
| 公开主构造函数 `Counter(seed)` | `try api.Counter.init(seed)` |
| 所有参数都有默认值 | `try api.Counter.initDefault()` |
| `Series(a: Int, b: Int = a + 2)` | `try api.Series.initWith1(a)` 或 `try api.Series.init(a, b)` |
| `fun add(n: Int)` | `try counter.add(n)` |
| `val initial: Int` | `try counter.getInitial()` |
| `var value: Int` | `try counter.getValue()` 和 `try counter.setValue(42)` |
| `var number: Int?` | `try obj.setNumber(null)`，`try obj.getNumber()` 返回 `?i32` |
| `data class Point(var x: Int, val y: Int)` | `var p = api.Point.init(40, 2);`，通过 `p.setX(41)` 写回 |
| 包级 `const val VERSION = 3` | `api.VERSION` 或 `api.getVERSION()` |
| 包级 `var bias = 0` | `api.setBias(2)` 和 `api.getBias()` |

- `init` 接受完整参数列表。省略末尾默认参数时，使用 `initWithN`，其中 N 表示保留的参数个数。全部省略时使用 `initDefault`。默认表达式、属性初始化和 `init` 块按 Kotlin 的顺序执行。
- 仅为公开的访问器生成入口。`val` 和 `private set` 不提供公开的 setter。自定义访问器会执行原 Kotlin 逻辑。可用同样的命名访问计算型包属性。带存储的包属性目前支持标量字面量和不可变字符串字面量。并发修改包级变量时应由调用方同步。
- 普通类、包含托管字段的数据类和需要隐藏内部存储的类型使用句柄。构造、读写和方法调用返回 Zig 错误联合，Kotlin 异常对应 `error.KotlinException`。返回对象时会创建独立的句柄，使用后请释放。
- 布局简单且字段公开的数据类继续按值传递。无分配、无异常的值操作可以直接调用。修改接收者的方法需要可写变量。Zig 字段访问仍可用于这些值类型。
- 托管对象保留了 `retain`、`persist` 和 `release` 这几个方法名。访问器、类名或保留操作发生名称冲突时，编译器会报告具体的 Kotlin 声明。

### 次构造函数和同名重载

[可运行示例](../examples/zig-dispatch)包括私有主构造函数、两个公开次构造函数、同名方法和显式擦除的泛型类。执行 `kzig build-exe examples/zig-dispatch --sdk=std --gc-stress -o build/dispatch`，再运行 `build/dispatch`，输出 `42`。

```kotlin
class Counter private constructor(var value: Int) {
    constructor(start: Int, add: Int) : this(start + add)
    constructor(enabled: Boolean) : this(if (enabled) 1 else 0)

    fun add(n: Int) { value += n }
    fun add(enabled: Boolean) { if (enabled) value++ }
}
```

混合工程里的 [Zig 调用方](../examples/zig-dispatch/bridge.zig)可以直接使用相同的名字。

```zig
const api = @import("kotlin.demo.dispatch");
const counter = try api.Counter.init(20, 20);
defer counter.release() catch @trap();
try counter.add(true);
try counter.add(1);
```

编译器遵循 K2 已解析的 `this(...)` 委托链。即使通过多层次构造函数创建对象，属性初始化和 `init` 块也只执行一次。先执行委托目标的函数体，再执行调用者的函数体。没有主构造函数的类也可以直接导出其公开构造函数。私有构造函数可参与内部委托，不能从 Zig 直接选中。

**同参数个数的重载**可以按常规写法调用，适用于顶层函数、方法和构造函数。Zig 在编译期根据参数类型选择目标，选定后才执行调用。返回类型和是否需要 `try` 都由选中的目标决定。

- 优先匹配精确类型，其次考虑可空提升和数值字面量。未标注类型的整数和浮点字面量分别优先匹配能容纳它的 `i32` 和 `f64`。已标注类型的整数不会自动转成其他位宽。
- 转换代价相同时优先选择非泛型声明，然后选择使用默认参数较少的声明。若仍有并列，Zig 会报告 `ambiguous Kotlin overload`。例如同时提供 `Byte` 和 `Short` 重载时，用 `@as(i16, 1)` 明确选择后者。无适用签名时报告 `no matching Kotlin overload`。
- 泛型与普通函数同名时，可通过具体参数类型选择普通重载，也可以在实参前明确传入 `comptime` 类型，指定泛型重载。

**参数个数不同的重载**使用同名元组入口。混合构建会对能识别的 Kotlin 包、类型别名、带类型的函数参数、构造所得的对象以及返回类型明确的工厂结果补上元组。独立编译的 Zig 调用方和无法静态识别的接收者可以直接使用下表的写法。Zig 本身要求每个函数声明有固定数量的参数。

| 调用情形 | 混合工程 | 独立 Zig 库 |
|---|---|---|
| 无参构造 | `T.init()` | `T.init(.{})` 或 `T.initDefault()` |
| 单参构造 | `T.init(true)` | `T.init(true)` |
| 双参构造 | `T.init(20, 20)` | `T.init(.{ 20, 20 })` 或 `T.initWith2(20, 20)` |
| 不同参数个数的方法 | `c.sum(40, 2)` | `c.sum(.{ 40, 2 })` 或 `c.sumWith2(40, 2)` |

`WithN` 便捷入口只在名称可用时生成。同一组中泛型参数个数也不一致时，独立调用方可将显式类型与普通参数一起放入元组，如 `api.specific(.{ i32, 42 })`。详见[独立调用测试](../tests/native/zig-dispatch/check.zig)和[混合工程测试](../tests/native/zig-dispatch/bridge.zig)。

### 从 Zig 调用 Kotlin 泛型

泛型类和顶层泛型函数先接收 Zig 的 `comptime` 类型参数。泛型成员方法把类型实参放在接收者之后。类型分派在编译期完成。

```zig
const box = try api.Box(api.Counter).init(counter);
defer box.release() catch @trap();
const same = try box.getValue();
defer same.release() catch @trap();
try same.setValue(42);

const answer = api.choose(i32, 42, 0, false);
const wide = try counter.echo(i64, 42);
```

Kotlin 声明遵守已有的[泛型约束](layout-specialization.md)。接受任意类型时使用 `@AllowAnyBound`。编译器为满足约束的布尔值、8 至 64 位有符号及无符号整数、`f32`、`f64` 和导出包中的具体公开类生成实现。接口中已有字符串时，可以通过 `@TypeOf(textHandle)` 传入字符串句柄的类型。显式擦除的参数仍以具体类型出现在 Zig 接口中。

同工程中，编译器会从能够识别的包限定调用中提取多参数泛型的类型组合。独立发布时可重复使用 `--zig-specialize` 精确指定某个声明的类型组合。未指定时会枚举适用的组合，每个声明自动展开最多 256 组。类型无法匹配时 Zig 在编译期报错。下面的命令为 [Api.kt](../tests/native/zig-kotlin/Api.kt) 中的 `first` 发布两种调用形式。

```sh
kzig compile tests/native/zig-kotlin/Api.kt --sdk=std \
  --zig-export demo.api \
  --zig-specialize demo.api.first=i32,bool \
  --zig-specialize demo.api.first=f64,i64 \
  -o build/api.zig
```

可参照[独立 Zig 测试](../tests/native/zig-kotlin/check.zig)验证默认参数、自定义属性、泛型容器和跨线程成员调用。

### 显式擦除泛型

`@Erased` 可以用于泛型函数、泛型成员和类。Zig 仍使用具体的类型实参。下例中的两个 `Cell` 共用 Kotlin 的底层存储布局和 `replace` 方法实现，Zig 则保留各自的句柄类型。

```kotlin
import kzig.AllowAnyBound
import kzig.Erased

class Cell<@Erased @AllowAnyBound T>(var value: T) {
    fun replace(next: T): T {
        val old = value
        value = next
        return old
    }
}
fun <@Erased @AllowAnyBound T> echo(x: T): T = x
```

```zig
const ints = try api.Cell(i32).init(41);
defer ints.release() catch @trap();
const flags = try api.Cell(bool).init(false);
defer flags.release() catch @trap();
_ = try ints.replace(42);
try flags.setValue(true);
const answer = try api.echo(i32, try ints.getValue());
```

- 调用边界对标量和值类型装箱，托管对象保留原对象身份。恢复具体类型时沿用 Kotlin 的类型检查。产生分配或可能抛出异常的入口要用 `try`。装箱需要运行时和 GC。
- `Cell(i32)` 和 `Cell(bool)` 不能互换。可空参数、接口上界以及 `@Erased` 与 `@Specialized` 的混合参数可参照 [Api.kt](../tests/native/zig-dispatch/Api.kt)。`--zig-specialize` 仍决定哪些具体类型能从 Zig 选中。
- 依赖元素物理布局的存储（例如 `Array<T>`）仍须保留相应类型参数。对同一参数同时标注 `@Erased` 和 `@Specialized`、`reified` 或要求展平时会有编译诊断。

### 托管对象

[Objects.kt](../tests/native/zig-handles/Objects.kt) 导出了一个 `Counter`。独立的 [Zig 调用方](../tests/native/zig-handles/check.zig)可以跨调用持有对象。

```zig
const api = @import("objects.zig").kotlin.demo.objects;
const first: api.Counter = try api.create(40);
const saved = try first.retain();
try first.release();
defer saved.release() catch @trap();
try api.add(saved, 2);
if (try api.read(saved) != 42) @trap();
```

每个返回的句柄拥有一个共享 GC 根。可空身份对象使用 `?Handle` 和 `null`。普通 Zig 赋值会复制同一个令牌。请先区分持有方式，再确定由哪一方释放。

| 操作 | 新句柄的可用范围 |
|---|---|
| 调用 `api.create(40)` 等 Kotlin 工厂 | 普通句柄，限创建线程使用。嵌套回调中创建的普通句柄在外层 Kotlin 入口退出时失效 |
| `try handle.retain()` | 独立引用，继承原句柄的线程和生命周期范围 |
| `try handle.persist()` | 独立持久引用，保留同一个对象的身份，可交给其他线程，也可在创建线程退出后继续使用 |
| `try handle.release()` | 撤销当前令牌，使用同一令牌的副本一并失效，其他独立引用继续有效 |

```zig
const local = try api.create(40);
const shared = try local.persist();
try local.release();
defer shared.release() catch @trap();
// 工作线程可使用 shared。需要独立持有时，在线程启动前先 retain。
try api.add(shared, 2);
```

独立 Zig 调用创建的普通句柄要在创建线程退出前释放。持久句柄和持久闭包都需要显式释放。最后一个根撤销后，共享 GC 可在下一轮回收不可达的对象。

### 并发调用和释放

每次调用会检查类型和令牌版本，并为正在执行的调用单独持有一个根。如果调用先获得这个根，即使另一线程随后释放了原令牌，当前调用仍能安全完成。释放后发起的新调用会失败。被撤销的槽位重用时会更换版本号。

托管入口和持久回调在当前线程注册 GC 状态，离开时恢复此前的状态。运行时将这些入口执行的 Kotlin 代码串行化。在调用外部 Zig 时让出执行权，其他线程可进入回调或推进收集。请自行同步 Zig 端的队列、注册表和其他直接共享的状态。跨越外部调用的多步操作不保证原子性。可查看[并发释放测试](../tests/native/zig-lifetime/check.zig)和[对应的 Kotlin 入口](../tests/native/zig-lifetime/Api.kt)。

托管入口和持久回调返回 Zig 错误联合。使用过期、类型错误或在其他线程创建的普通句柄会产生 `error.InvalidKotlinHandle`。Kotlin 函数抛出的异常映射到 `error.KotlinException`。句柄需要 GC，不能用于 `--no-gc` 或 `--no-runtime`，也不作为 C ABI 或跨版本二进制格式发布。

执行 `./gradlew checkZigProjections` 可以复跑[原生类型、C ABI 和反向导入验证](../tests/native/zig_projections.py)。`./gradlew checkZigInterop` 还会运行常规互操作回归。
