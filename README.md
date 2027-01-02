# kZig

kZig 是一门面向原生开发的实验性编程语言，沿用 Kotlin 的语法和 K2 编译器前端。它可以通过 Zig 工具链直接构建原生程序和库，也可以输出可读的 Zig 源码。

kZig 支持在同一个程序中使用垃圾回收、Arena 和手动内存管理。编译器会检查引用的生命周期，按需引入运行时组件，并通过 C ABI 与现有原生代码交互。

Kotlin 可以[直接调用 Zig 函数](docs/zig-interop.md)。例如，在同一源码目录下，用 `import zig.math.add` 就能调用 `math.zig` 中的 `pub fn add`。使用 [`zig.native` 和 `zig.types`](docs/zig-projections.md) 可保留 Zig 原生数组、指针与错误联合。原生视图支持同步捕获闭包、[跨线程持久回调](examples/zig-closure)和 Zig 编译期类型计算。Zig 也能按包名导入 Kotlin 的公开声明，[直接构造对象、访问属性和调用泛型方法](examples/zig-kotlin)，支持[次构造函数、同名重载和显式擦除泛型](examples/zig-dispatch)，并通过 `persist()` 跨线程持有托管对象。
