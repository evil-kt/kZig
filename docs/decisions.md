# 设计决策与待验证项

[项目简介](../README.md) · [实施清单](../TODO.md) · [验收矩阵](validation.md)

**已确认**描述实现要保留的行为。**候选**给出第一个值得试的实现。**待决**表示仍有会影响使用方式或正确性的选择。正式工程的验证证据见[实施记录](progress.md)，独立原型见[实验记录](prototype.md)及[微基准](validation.md#tags)。

当前选择、原型边界及后续可选方向集中在[设计复核](review.md)。下文保留最初的比较维度。

## 当前基线

| 主题 | 已确认的方向 | 对实施的影响 |
|---|---|---|
| 语言 | 独立的 kZig，持续跟进 Kotlin 语法，尽量复用标准库 API 和源码 | 优先普通 API、内建函数、注解和 FIR 扩展，控制解析器改动。无需 KMP 接入或 Kotlin/Native 兼容 |
| 编译 | FIR 介入语义，FIR2IR 后接管。首个后端输出可读 Zig | 不把直连 Zig AST、ZIR 或自定义 IR 协议列为 M0 依赖 |
| 工程 | 六个起步模块，按 F01 拆出 lowering 与 analysis，可嵌入 driver 与独立 CLI | 工具可在同一进程连续编译。主机 JVM 与目标 Runtime 分离 |
| 依赖 | 源码联合分析，本地 KLIB 可删除重建 | 早期不发布 IR 库，独立二进制默认使用 C ABI |
| 对象 | Class 有身份，data class 默认值语义，`@IdentityClass` 保留身份和数据方法 | 值里持有 Class 可隐式使用引用。显式 Ref 解决值的间接访问 |
| 布局 | 同一最终程序内每个具体类型一种布局 | C 约束沿内联关系传递并统一生效。撤销按参数布局组合做函数特化的方案 |
| 内存 | Scope 选择追踪上下文。自管空间不自动追踪。严格区域主体免受 GC 暂停 | 首版拒绝显式区域逃逸。严格区域可以通过合法的自管缓冲区输入输出 |
| 回收 | 线程私有与共享堆独立，单代、精确、非移动式标记清扫 | 不做年龄晋升、默认 ARC 或移动式回收。共享回收选择性暂停访问者 |
| 运行 | 能力按需组装，保留 nostd、UEFI 和 freestanding 方向 | 对裁剪配置给出能力依赖和链接证据。具体开关名称仍是草案 |

## 需要实验后决定的细节

<a id="d01"></a>

### D01 · K2 平台适配与缓存

**候选**　从已验证的 2.5.0 编译器依赖开始，先封装现有配置。优先验证公开扩展点和最小的内部适配，暂不维护完整上游分支。

**决定依据**　用 [M1](../TODO.md#m1) 和 [M4](../TODO.md#m4) 的例子分别检查平台内建声明、FIR 成员解析和 KLIB 往返。记录必须修改上游的最小例子及升级成本。可参考 [Kotlin 编译器扩展点](https://kotlinlang.org/docs/custom-compiler-plugins.html)与 [KLIB 格式](https://kotlinlang.org/docs/native-libraries.html)。

<a id="d02"></a>

### D02 · 引用表示与布局选项

**候选**　采用机器字宽、对齐允许时使用低两位标签。静态来源可省略解析。保留扩展表示。`DefaultCStruct` 的作用范围及是否提供反向注解仍待决定。

**决定依据**　[对齐与性能实验](validation.md#tags)需要在正式后端重做。实测内部字段、低对齐地址、根句柄版本号、符号边界和内存占用。显式和传递的 C 约束必须被满足，不能局部退回不兼容布局。[Zig 目标 C 布局](https://ziglang.org/documentation/0.17.1/#extern-struct)是可验证的后端选项。

<a id="d03"></a>

### D03 · 接口与装箱后的值语义

**当前取舍**　普通接口配合闭世界分派已覆盖 [T05–T06](progress.md#m3)。`@ValueInterface` 增加实现类型限制，为[泛型字段展平](layout-specialization.md)提供声明级保证。值装箱后保存独立副本，原变量的后续写入不影响该副本。身份类型保留指向原对象的引用。[可变方法实测](../tests/testData/inputs/Mutating.kt)选择修改盒内的值，接口别名共享该副本。擦除后的业务身份比较仍需继续收敛。

**决定依据**　[类型用例 T05、T06](validation.md#types)要同时验证两种不同大小的值、身份对象、引用别名和异构容器。先记录普通接口的可表达范围、复制行为及装箱成本。若只需要消除已知目标的虚调用，先通过 IR 优化解决。

<a id="d04"></a>

### D04 · 异常与字符串

**候选**　初版基于 UTF-16 码元兼容常见 String API，暂缓 SSO 和共享切片。异常优先验证显式传播路径，同时保留平台原生展开方案。

**决定依据**　按 [M5](../TODO.md#m5) 比较正常路径成本、异常清理次数、栈信息、严格区失败和精简环境依赖。对齐 [Kotlin 异常匹配语义](https://kotlinlang.org/spec/exceptions.html)与 [JVM 异常处理顺序](https://docs.oracle.com/javase/specs/jvms/se25/html/jvms-2.html#jvms-2.10)。

<a id="d05"></a>

### D05 · Ref 权限和所有权

**待决**　强根与自管内存的释放权是否独立于访问句柄。值临时量、计算属性和可能扩容的容器能否产生持久 Ref。

**决定依据**　先实现可证明的稳定位置借用。用 [R01–R08](validation.md#refs) 及 [H04、H06](validation.md#shared) 检查复制、撤销、重复释放、部分初始化和回调排空。任何方案都不能让自管内存变成隐式强根或恢复被收窄的写权限。

<a id="d06"></a>

### D06 · 严格区边界

**待决**　如何表达可用的外部函数契约、容量耗尽策略、受限失败结果，以及哪些阻塞操作可以进入严格区域。

**决定依据**　[H03](validation.md#shared) 中的两个方向都必须有进度，外部准备和恢复时间单列。若某次调用可能依赖已暂停线程持有的锁，先拒绝进入严格区，或将调用移到已明示的交接阶段。

<a id="d07"></a>

### D07 · 并发、回收参数与后续优化

**待决**　未同步普通字段的数据竞争语义、原子与锁的可见性、未知 C 回调的进入协议、GC 预算和页大小。

**决定依据**　先跑 [本地与共享对象图](validation.md#local) 和 [并发时序](validation.md#shared)。统计共享参与率、暂停时间、重复扫描量及内存峰值。把工作负载和测量误差一起记录。先确保同步清扫正确，再根据数据决定是否尝试后台清扫。可参考 [Shadow Stack](https://llvm.org/docs/GarbageCollection.html#the-shadow-stack-gc) 与 [Mono 协作式暂停](https://www.mono-project.com/docs/advanced/runtime/docs/coop-suspend/)。
