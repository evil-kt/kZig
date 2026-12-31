# 值布局、泛型边界和函数实现复用

[对象模型](types.md) · [函数效果](effects.md) · [泛型依赖追踪](generic-dependencies.md) · [三种策略的基准测试](generic-benchmarks.md) · [构建与编辑器](tooling.md)

kZig 先收集逻辑签名和所需类型，确定可寻址布局，再按实际依赖为同一声明的实例分组。每个物理函数只生成一份函数体并完成效果、借用和能力分析。逻辑参数约束和每个调用边界仍单独检查。见[分组流程及编译基准](physical-functions.md)。

## 声明布局约束

使用 `import kzig.*`。以下注解在编译时检查，不需要额外的运行时反射。

| 注解 | 位置 | 保证 |
|---|---|---|
| `@MustAuto` | 值类型 | 保持自适应布局。直接或传递的 `@CStruct`、全局 `--default-c-struct` 与它冲突时编译失败 |
| `@Inline`、`@Inline(depth = 1)` | 存储属性 | 把逻辑字段展开到宿主。默认递归，深度从 1 开始，沿每条路径分别计数 |
| `@ValueInterface` | 接口 | 所有实现必须是值类型。子接口继承限制 |
| `@MinSize(n)`、`@MaxSize(n)` | 值类型或类型参数 | 以字节检查存储大小，包含尾部填充 |
| `@MaxAlign(n)` | 值类型或类型参数 | 对齐上限，参数为正的 2 的幂 |

`@MustAuto` 只约束布局策略。给固定容量程序控制数组步长时，可以同时使用 `@MaxSize`。大小超限不会自动改变 ABI、装箱或分配域。严格 Arena 的实际预算还要计入序列描述符、快照、对齐和中间存储。

```kotlin
import kzig.*

@CStruct data class A(var x: Byte, var y: Int)
@CStruct data class B(var a: A, var z: Byte)
data class Original(var b: B, var flag: Byte)
@MustAuto @MaxSize(12)
data class Shallow(@Inline(1) var b: B, var flag: Byte)
@MustAuto @MaxSize(8)
data class Deep(@Inline var b: B, var flag: Byte)
```

macOS arm64 上，该例的完成布局如下。偏移相对于值的起点。

| 值类型 | 字段和偏移 | 大小 |
|---|---|---:|
| A | x@0、y@4 | 8 B |
| B | a@0、z@8 | 12 B |
| Original | b@0、flag@12 | 16 B |
| Shallow | b.a@0、b.z@8、flag@9 | 12 B |
| Deep | b.a.y@0、b.a.x@4、b.z@5、flag@6 | 8 B |

A 和 B 的独立 C 布局不变。一个展平字段只提供逻辑字段树，宿主重新安排叶字段。到达深度上限时保留完整子值，采用它的独立布局。被展开类型内部的 `@Inline` 不会重置外层深度。C 布局宿主必须保留完整字段，不能使用 `@Inline`。给自适应宿主展平 C 来源是合法的。

## 地址和复制

- `val saved = row.b`、把 `row.b` 传给按值参数或按值返回，都会得到独立的 B 值。只复制存储状态，不重跑构造函数和 `init`。内部对象引用仍指向原对象。
- `row.b = replacement()` 先取得目标，再完整计算一次右侧，最后写入对应的叶字段。右侧求值失败时不会写回部分字段。结构相等、哈希、解构与 `copy` 遵循原有的逻辑属性。
- `Ref(deep.b)`、`Ref(deep.b.a)` 没有可借用的连续位置。`Ref(shallow.b.a)` 和 `Ref(deep.b.a.y)` 可按原有的可写性、稳定性和生命周期规则借用。需要整个 B 的独立地址时，先把它复制到局部变量。
- 对可写投影调用修改字段的成员方法时，编译器为宿主和字段路径生成直接操作原位置的实现。即使方法抛出异常，之前完成的写入仍可见。需要让接收者地址逃逸或持有整个投影的调用会被拒绝。
- 递归只展开具体、非空的值记录。普通 class、显式 Ref、容器、动态值、可空值和标量作为叶字段存储。GC、快照和布局索引使用实际物理路径。普通可空值仍包含其载荷，`T?` 和有限深度都不能解除无限尺寸递归。

## 泛型的类型和内存边界

```kotlin
import kzig.*

@ValueInterface interface Payload
data class Left(val time: Long, val mask: Int) : Payload
data class Right(val time: Long, val mask: Long) : Payload

data class Packet<@MaxSize(16) T : Payload>(
    @Inline val payload: T,
    val tag: Int
)

@CExport fun sample(n: Int) =
    Packet(Left(1, n), 2).tag + Packet(Right(1, 2), n).tag
```

两个 T 的独立大小都是 16 B。`Packet<Left>` 占 16 B，`Packet<Right>` 占 24 B。给 Packet 声明再加 `@MaxSize(16)` 后，第二个实例会触发错误。主机测试也覆盖了通过 C 布局传播触发的超限。

| 类型参数约束 | 检查规则 |
|---|---|
| `T : Upper` 或 `where` | 由 K2 检查上界。用户声明省略上界，或有效上界只有 Any、Any? 时默认报错 |
| `@AllowAnyBound T` | 仅解除这个参数的通用上界限制。不会自动擦除、装箱或允许展平 |
| `@LowerBound(Leaf::class) T : Parent` | 要求 `Leaf <: T <: Parent`，检查类或接口的名义继承关系。未标注时下界为 Nothing |
| `@ValueOnly`、`@IdentityOnly` | 限定值或身份表示。`@ValueOnly` 可接收基础数值或值记录 |
| `@CStructOnly` | 最终布局传播完成后，实参必须有 C 布局 |

直接标记 `@Inline` 的泛型字段要求其上界能证明值语义，例如 `T : Payload`，且最终实参必须能确定具体字段。只给出普通接口、Any 或 `@ValueOnly` 均不足以满足这个条件。以接口本身作为具体存储类型也不能直接展开，因为它的不同实现可有不同大小。

内存上下界默认从本次编译观察到的实参组合计算。普通 class 和 Ref 按引用槽计量，不包含间接持有的对象图。泛型类型的整体大小使用完成布局。没有实例就不虚构有限区间。显式约束在擦除之前记录的原始实参上验证，跨函数转发仍要满足下游约束。专用 SDK 编译路径和编译器内建声明保留上游通用泛型签名，普通源码依赖与主模块使用同一套规则。

## 函数特化与共享

```kotlin
import kzig.*

interface PairLike
data class Position(val x: Int, val y: Int) : PairLike
data class Size(val width: Int, val height: Int) : PairLike

fun <T : PairLike> choose(flag: Boolean, a: T, b: T): T =
    if (flag) a else b
fun <T : PairLike> box(x: T): Any = x
fun <T : PairLike> relay(x: T): Any = box(x)
```

`choose` 可以复用实现。按值调用时只转换已证明等价的物理字段，保留调用者的逻辑类型。`box` 要写入各自的类型编号，`relay` 也必须跟着分开。对递归调用，编译器沿着调用图不断拆分候选组，直到每个调用目标也属于相同的实现组。

- 只比较同一个泛型声明的具体实例。签名按大小、对齐、物理字段类型和偏移、扫描槽等比较。方法目标、装箱等会观察具体类型的操作保留对应实参。对无法在生成函数体之前确认的操作采用独立实现。隐式分配器参数和异常返回由物理调用图确定，导出和外部函数保持原 ABI。
- 对仅从一个 `ReadOnlyRef` 读取一个标量的函数，可以跨不同整体大小复用。要求实际字段类型和字节偏移相同、宿主为无引用值记录、引用非空且无额外失败路径。保留原 Ref 的域检查，按偏移读取目标标量。
- `@Specialized` 把对应的类型实参固定在实现分组键中。`@Erased` 要求统一使用动态表示，其他参数仍可分别特化。例如 `fun <@Specialized K : Key, @Erased V : Value> use(k: K, v: V)`。擦除引入的装箱及转换必须通过效果检查。
- `@Erased` 不能同时用于 `reified`、直接展平的参数或依赖该参数实际元素布局的签名，如 `Array<T>`。`@Specialized` 和 `@Erased` 互斥。匿名回调和作用域在调用点展开，不能要求独立的擦除函数体。
- `@SpecializationLimit(64)` 在超过 64 种实参组合时发出一次警告。默认阈值为每个声明 32 种。`strict = true` 改为编译错误。相同实参重复调用只计一次。超限不会自动改变存储、引入装箱或关闭展平。
- 递归存储检查、泛型参数替换增长和编译器资源预算分别处理。`Ref<Chain<T>>` 可以切断尺寸递归，`Ref<Chain<Wrap<T>>>` 仍会引起无限的类型展开。独立声明不共用原来的 256 个实例上限。

`--dump-layout` 展示最终物理路径、字节偏移及扫描槽。`--dump-analysis` 展示实参范围、实例数和共享后的实现数。`--emit-index` 里的 `generics`、`genericUses`、`specializations` 与 `functions[].implementation` 可从源码实参追溯到发出的实现。共享减少后端要生成的函数，前端仍需检查逻辑实例，机器码体积的变化还取决于目标优化器。

[布局测试](../compiler/driver/src/test/kotlin/org/kzig/driver/LayoutContractsTest.kt) · [特化测试](../compiler/driver/src/test/kotlin/org/kzig/driver/SpecializationTest.kt) · [展平原生程序](../tests/testData/inputs/Flat.kt) · [复用原生程序](../tests/testData/inputs/Sharing.kt)
