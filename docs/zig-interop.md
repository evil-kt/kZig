# 从 Kotlin 调用 Zig 函数

本文介绍常规 Kotlin 视图。需要保留定长数组、裸指针、错误集合、联合体和函数指针，或从 Zig 导入 Kotlin 包时，参见[原生类型投影与反向调用](zig-projections.md)。

将 `.kt` 和 `.zig` 一起交给 kZig。Kotlin 可以按包名导入 Zig 文件里的顶层 `pub fn`，也可以直接用全限定名。调用方无需写 `external fun`，Zig 端无需导出 C 符号。

## 运行示例

[math.zig](../examples/zig-interop/math.zig) 定义了一个按位宽回绕的加法。

```zig
pub fn add(a: i32, b: i32) i32 {
    return a +% b;
}
```

[Main.kt](../examples/zig-interop/Main.kt) 导入这个函数，并调用 Zig 的平方根内建操作。

```kotlin
import zig.math.add

fun main() {
    val n = add(20, 22)
    println(n)
    println(zig.builtin.sqrt(81.0))
}
```

按[直接构建说明](direct.md)准备原生工具链后，在仓库根目录运行以下命令。两行输出分别为 `42` 和 `9.0`。

```sh
./gradlew :tools:cli:installDist
KZIG="$PWD/tools/cli/build/install/kzig/bin/kzig"
"$KZIG" build-exe examples/zig-interop -o build/mixed
build/mixed
```

要检查生成的调用，可以分别传入文件，使用 Zig 0.17.1 编译输出。

```sh
"$KZIG" compile examples/zig-interop/Main.kt examples/zig-interop/math.zig -o build/mixed-src/main.zig
zig build-exe build/mixed-src/main.zig -femit-bin=build/mixed-source
build/mixed-source
```

## 解析和类型检查

- **路径**。目录输入下的 `math.zig` 对应 `zig.math`，`codec/bytes.zig` 对应 `zig.codec.bytes`。单独传入文件时使用文件名。CLI 的 `--dep util=src/lib` 为该目录加上 `util/` 前缀，目录内的 `math.zig` 对应 `zig.util.math`。Gradle 的源码目录同样接收两类文件。嵌入式调用直接把逻辑路径以 `.zig` 结尾的 `SourceInput` 放进 `CompilationRequest.sources`。
- **名称**。使用普通标识符命名路径分量、函数和参数。可用 `import zig.math.add as sum` 解决同名冲突。顶层私有函数不会进入 Kotlin 的名称查找。结构体和枚举上的公开 `self` 方法作为扩展函数导入。保留 `zig.builtin` 和 `zig.std`。
- **检查**。[签名扫描器](../compiler/frontend/src/main/kotlin/org/kzig/frontend/ZigScanner.kt)读取顶层声明，跳过注释和字符串。编译器给 K2 生成临时签名，按解析出的符号绑定调用。参数类型、返回类型、命名参数和可见性服从 Kotlin 规则。函数体由 Zig 在原生构建时检查。普通 Zig 函数的效果按未知外部调用处理，无法据此证明 `@NoAlloc` 等约束。
- **范围**。表格列出标量映射，后文介绍值类型、泛型和借用。遇到不支持的公开签名时，编译器会报告 Zig 源码位置。暂不支持多级指针、哨兵、联合体和内嵌定长数组字段。

| Zig | Kotlin |
|---|---|
| `i8`、`i16`、`i32`、`i64` | `Byte`、`Short`、`Int`、`Long` |
| `u8`、`u16`、`u32`、`u64` | `UByte`、`UShort`、`UInt`、`ULong` |
| `f32`、`f64` | `Float`、`Double` |
| `bool` | `Boolean` |
| `isize`、`usize`（标量） | `Long`、`ULong`，当前目标均为 64 位 |
| `void`（仅返回值） | `Unit` |

## 结构体和枚举

执行 `kzig build-exe examples/zig-types -o build/geometry`，再运行 `build/geometry`。示例从 [geometry.zig](../examples/zig-types/geometry.zig) 导入类型和函数，输出依次是 `42`、`42`、`9` 和 `42`。

```zig
pub const Axis = enum(u8) { x = 7, y = 42 };
pub const Point = struct { x: i32, y: i32 };

pub fn shift(point: Point, comptime axis: Axis, amount: i32) Point {
    var moved = point;
    switch (axis) {
        .x => moved.x += amount,
        .y => moved.y += amount,
    }
    return moved;
}
```

[Kotlin 端](../examples/zig-types/Main.kt)可以直接构造对象、读取字段和使用枚举成员。

```kotlin
import zig.geometry.*

fun moveUp(p: Point): Point = shift(p, Axis.y, 22)
fun answer(): Int = moveUp(Point(x = 10, y = 20)).y
```

- `pub const Name = struct { ... };` 映射为 Kotlin 值类型，字段可用位置参数或命名参数初始化。支持普通、`extern` 和 `packed` 结构体，字段可以是已支持的标量、其他值结构体、枚举、指针或切片。简单数字、布尔和枚举字面量可作为字段默认值。复杂初始化表达式需要在 Kotlin 显式传值。
- 转换按字段名递归进行，Zig 和 Kotlin 可各自选择字段布局。指针和切片字段遵循下文的借用规则。不同模块的同名类型保持独立。Zig 文件可以通过 `const model = @import("model.zig");` 在签名中引用 `model.Point`。
- 闭合的 `enum` 和 `enum(u8)` 等有整数标签的枚举按成员名互转。上例中 `Axis.y.ordinal` 是 `1`，Zig 端的实际标签是 `42`。不能把 Kotlin 的声明顺序当成 Zig 的整数标签。
- 导入 `zig.model.*` 时也会导入公开的 `self` 方法。按值和只读方法可以写作 `p.total()`，修改原值的方法用 `kzig.Ref(p).moveX(2)`。仅导入类名时，请同时导入用到的扩展函数。静态成员和普通嵌套声明目前不投射到 Kotlin。
- 对于结构体或枚举的单指针，编译器在调用期间准备原生值。相同类型、相同地址的引用共享临时值。可写指针的修改在调用结束时写回，包括 Zig 返回错误的路径。避免同时借用整个结构体和它的内部字段，这两种表示没有统一的原生地址。

## 结构体数组、指针字段与非穷尽枚举

[批处理示例](../examples/zig-aggregates)把三种能力放在一起。运行 `kzig build-exe examples/zig-aggregates -o build/batch`，再执行 `build/batch`。输出依次为 `42`、`done`、`253` 和 `false`。

[batch.zig](../examples/zig-aggregates/batch.zig) 只更新状态为 `ready` 的任务。每个任务的 `count` 指向调用方持有的计数器。

```zig
pub const State = enum(u8) { ready = 1, done = 7, _ };
pub const Job = struct { state: State, count: *i32 };

pub fn process(jobs: []Job) []const Job {
    for (jobs) |*job| {
        if (job.state == .ready) {
            job.count.* += 1;
            job.state = .done;
        }
    }
    return jobs;
}
```

[Main.kt](../examples/zig-aggregates/Main.kt) 让两个任务引用同一个计数器。第二个任务的状态来自当前版本未定义的数值。

```kotlin
import kzig.Ref
import zig.batch.*

fun run() {
    var counter = 41
    val jobs = arrayOf(Job(State.ready, Ref(counter)), Job(State(253u), Ref(counter)))
    val snapshot = process(jobs)
    println(counter)
    println(jobs[0].state.name ?: "unknown")
    println(snapshot[1].state.rawValue.toInt())
    println(snapshot[1].state.isKnown)
}
```

**非穷尽枚举**。带尾部 `_` 的 Zig 枚举需要显式指定 8、16、32 或 64 位有符号或无符号整数。Kotlin 使用带 `rawValue` 的值类型，原始整数的宽度和符号保持不变。可用 `State.ready`、`State(253u)` 或 `State.fromRaw(253u)` 构造。已知成员按 Zig 实际标签匹配，`ordinal` 按声明顺序计算。未知值的 `name` 为 `null`，`ordinal` 为 `-1`，`isKnown` 为 `false`。用 `when` 返回结果时需处理 `else`。传回 Zig 时使用原始整数。

**数组转换**。`[N]Job`、`[]Job`、`[]const Job`、`*[N]Job` 和 `[*]Job` 接收 `Array<Job>`。枚举数组也支持这些形式。每次调用按字段生成连续的 Zig 临时存储，同一数组的多个参数共享存储。传入 `Ref(jobs[i])` 和数组时，指针与相应元素共享地址。按值数组与只读切片不写回元素，可写切片和可写指针的修改在调用结束时写回，包括 Zig 返回错误的路径。返回的定长数组或切片复制为独立的 Kotlin 数组，元素内的引用继续指向原对象。

**指针字段**。`*T`、`*const T` 分别接收 `Ref<T>`、`ReadOnlyRef<T>`。加 `?` 后允许传入 `null`，也可使用 Zig 的 `= null` 默认值。嵌套结构体和递归单指针可共享目标或形成环。`[*]T`、`*[N]T`、`[]T` 及其只读形式用数组承载，字段中的字节和码元缓冲区分别使用 `ByteArray` 和 `CharArray`。多元素裸指针没有长度，调用双方需约定边界。

**返回与写回**。指针只能回到本次调用已借入的同类型、权限兼容的引用，允许在这些引用之间重新指向。指针或切片字段重新绑定时还需匹配已借入的数组首地址和可知长度。偏移或缩短的切片可以作为函数的独立返回值复制，不能写回成原数组字段。发现非法地址或权限升级时抛出 `IllegalArgumentException`。结构体写回前先校验整批字段，直接通过标量指针或基本类型数组完成的写入无法回滚。Zig 端仍须遵守借用期限。

[原生回归](../tests/native/zig-aggregates)覆盖同址别名、循环引用、非法指针、GC 压力、自管内存和未知整数标签。

## 泛型和编译期参数

```zig
pub fn bigger(comptime T: type, a: T, b: T) T {
    return if (a > b) a else b;
}

pub fn twice(value: anytype) @TypeOf(value) {
    return value + value;
}
```

`bigger(20, 42)` 推导出 `i32`，`bigger<Long>(7L, 9L)` 显式选中 `i64`。编译器把具体类型插回 Zig 签名中原来的位置。多个类型参数按声明顺序提供。只有返回类型或函数体用到类型参数时，可以写 `width<Point>()`。每个 `anytype` 独立推导，`@TypeOf(value)` 可用于后续参数和返回值。Kotlin 检查参数类型，具体 Zig 操作能否对该类型实例化由原生构建检查。

- **编译期值**。普通 `comptime` 值参数保留在 Kotlin 参数列表中。使用字面量、可折叠的 `const val`、枚举成员或由常量构成的值。运行时数据会在 Kotlin 调用点报错。编译期 `[]const u8` 和 `[]const u16` 字符串直接生成 Zig 常量。对于 `comptime n: usize, data: [n]i32`，调用可以写作 `reorder(3uL, intArrayOf(1, 2, 3))`。长度必须在 `0..Int.MAX_VALUE` 内，运行时数组长度也必须与 n 一致。
- **泛型值与切片**。支持标量、导入的值类型、字符串和受支持元素的数组。泛型值中的 `String` 对应 `[]const u16`。单类型参数的 `[]const T` 或 `[]T` 可以从 `Array<T>` 和基本类型数组推导 T。基本类型数组使用具体重载，例如 `IntArray` 传入 `i32`。结构体和枚举元素通过 `Array<T>` 推导，借用和写回规则与具体签名相同。
- **泛型结构体**。形如 `pub fn Duo(comptime T: type) type { return struct { left: T, right: T }; }` 的工厂可以直接写作 `Duo(1, 2)` 或 `Duo<Int>(1, 2)`。常规视图支持直接返回单个结构体定义、只接收类型参数的工厂。需要运行 Zig 编译期计算、组合长度参数和类型参数或反射返回字段时，使用[原生类型投影](zig-projections.md)。

[混合测试](../tests/native/zig-types)包含泛型方法、跨文件嵌套类型、不连续枚举标签、同址指针、编译期字符串和固定长度数组。

## 数组、切片和指针

运行 `kzig build-exe examples/zig-storage -o build/buffers` 后执行 `build/buffers`。[Kotlin 示例](../examples/zig-storage/Main.kt)用三种方式传入同一组数据。[Zig 端](../examples/zig-storage/buffers.zig)先通过切片修改数组，再按值接收定长数组并返回副本，最后用指针修改原数组的一个元素。前两行输出分别是 `42` 和 `21`。

| Zig 参数 | Kotlin 实参 | 语义 |
|---|---|---|
| `[N]T` | 基本类型数组或 `Array<T>` | 长度必须等于 N，按值传入 |
| `*[N]T`、`*const [N]T` | 同上 | 检查长度后借用，可写版本原地修改 |
| `[]T`、`[]const T` | 同上 | 借用实际元素及长度，空数组也可以传入 |
| `[*]T`、`[*]const T` | 同上 | 仅传首地址，调用方须按 Zig 接口另外提供长度 |
| `*T`、`*const T` | `kzig.Ref<T>`、`kzig.ReadOnlyRef<T>` | 借用一个标量或导入的值类型，可以传入兼容的自管内存引用 |
| `?*T`、`?*const T` | 对应的可空引用 | `null` 原样传递 |

如 `[]i32` 可接收 `IntArray` 或 `Array<Int>`。基本类型数组中，`u8`、`u16`、`u32`、`u64` 分别使用 `ByteArray`、`CharArray`、`IntArray`、`LongArray` 的相同宽度位表示。普通 `Array<T>` 也可使用标量、导入的结构体和枚举，例如 `Array<UInt>`、`Array<Job>`。参数的各个 Kotlin 视图会生成重载，单个函数最多生成 256 个组合。

**借用只在本次调用内有效。** Zig 代码负责遵守只读权限、数组边界和借用期限。不得保留或释放传入的地址，不能在返回后异步使用。编译器按 Kotlin 顺序计算参数，转换与调用时保活原始对象。普通用户 Zig 函数仍不能在严格 Arena 内调用。

**返回值的归属**。定长数组和切片复制到当前内存域，修改原数据不会改变结果。返回的切片必须指向调用方借出的存储或其他能存活到复制完成的数据，不能指向 Zig 函数的局部变量。转换过程不会接管或释放 Zig 自行分配的存储。单指针只能返回同元素类型、权限兼容的传入指针，kZig 核对地址后沿用原引用。可空指针还可以返回空值。暂不支持返回任意新地址、数组指针和多元素裸指针。

## 字符串和错误

- `String` 传给 `[]const u16` 时直接借用 UTF-16 码元，传给 `[]const u8` 时临时编码为 UTF-8。两个签名也可接收对应的数组。字符串不能传给可写切片。
- `[]const u16` 和 `[]const u8` 返回值分别按 UTF-16 码元和 UTF-8 字节复制成 `String`。内嵌零字符保留。要返回任意二进制字节，使用 `[]u8` 或 `[N]u8`，Kotlin 得到 `ByteArray`。
- 定长数组长度不符、无效的 UTF-8 转换、返回未借入的指针会抛出 `IllegalArgumentException`。Zig 的 `!T` 支持推导错误集合，`error.Bounds` 转为 `IndexOutOfBoundsException`，`error.OutOfMemory` 转为 `OutOfMemoryError`，其他错误转为 `IllegalStateException`。
- [原生测试](../tests/native/zig-storage)覆盖 GC 压力、自管内存、指针别名、切片副本、内嵌零字符、未配对代理码元和分配失败。

## 构建产物与标准库

后端直接发出形如 `@import("kzig_import_…zig").add(a, b)` 的 Zig 调用。它保留 Kotlin 的求值顺序，`--emit-header` 只列 C 接口。用户手写的 `external fun` 仍用于 [C ABI](guide.md)。

使用 `compile` 时将 `-o` 指向源码目录外的文件。输出的 `.zig`、`.kzast` 或 `.kza` 依赖同目录的 `kzig_import_*.zig`，移动时一起复制。Zig 文件间的 `@import("sub/helper.zig")` 按原文件的相对路径解析，依赖文件要在同一源码模块的输入中。使用普通字符串字面量指定相对路径。编译器只发布可达的 Zig 文件，模块内容参与文件名和 KLIB 缓存校验。直接 `build-exe` 等命令在临时目录处理这些文件。

[Core SDK](sdk.md) 和应用共享一组[具有具体类型的 Zig 内建与数学函数](../compiler/core/src/main/kotlin/org/kzig/core/SdkPrimitive.kt)。例如 `zig.builtin.popCount(x)`、`zig.builtin.sqrt(x)` 和 `zig.std.math.pow(x, y)`。这些入口可直接使用，当前仅开放清单中的重载。要验证两种编译路径和保存后的产物，运行 `./gradlew checkZigInterop -Pkzig.zig=/path/to/zig`。
