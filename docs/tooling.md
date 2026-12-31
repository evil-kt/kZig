# 构建工具与编辑器提示

[使用指南](guide.md) · [编译管线](architecture.md) · [运行记录](progress.md)

## Gradle 插件

仓库提供本地插件 `org.kzig`，当前通过组合构建使用。没有发布到插件仓库。实际用例见 [settings.gradle.kts](../examples/gradle/settings.gradle.kts) 和 [build.gradle.kts](../examples/gradle/build.gradle.kts)。

```kotlin
// settings.gradle.kts
pluginManagement {
    includeBuild("../kZig")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
```

```kotlin
// build.gradle.kts
plugins { id("org.kzig") }

kzig {
    sourceDirectory.set(layout.projectDirectory.dir("src/main/kzig"))
    dependency("math", layout.projectDirectory.dir("vendor/math"))
    baseName.set("app")
    emitHeader.set(true)
    emitIndex.set(true)
    useKlibCache.set(false)
}
```

将 `includeBuild` 的值改成仓库相对路径。未使用源依赖时可以省略 `dependency`。`compileKZig` 的默认源目录为 `src/main/kzig`，默认文件名为 `main.zig`。`assemble` 依赖该任务。输出位于 `build/generated/kzig`。目标源码生成不需要安装 Zig。

Gradle 任务在独立的 worker 进程中运行编译器，避免连续构建时反复把 K2 类加载到 Gradle 守护进程的元空间。代价是启动编译进程的时间。CLI 和 worker 共用源码读取和发布实现。依赖模块的修改触发[函数约束](effects.md)错误时，本次构建失败，上一轮成功的 Zig、C 头文件和分析索引保持一致。

| Gradle 选项 | 对应语义 |
|---|---|
| `targetArch`、`targetOS`（也可用 `targetOs`）、`targetLib` | 分项选择架构、操作系统和库环境 |
| `target`、`defaultCStruct` | 组合目标名和默认布局 |
| `emitHeader`、`emitIndex` | C 头文件与编辑器索引，默认分别为关、开 |
| `noRuntime`、`noGc`、`noStd`、`noExceptions`、`singleThreaded` | 与 CLI 同名能力约束 |
| `gcStress`、`optimizeTemporaries`、`experimentalTasks`、`stackTraces` | 强制本地 GC、临时放置优化、局部任务实验、异常调用点，均默认关闭 |
| `useKlibCache` | 开启本地 KLIB 复用，默认关闭，与 Gradle 构建缓存分开 |

例如为 AArch64 Linux 生成使用 glibc ABI 的 Zig 源码。

```kotlin
kzig {
    targetArch.set("aarch64")
    targetOs.set("linux")
    targetLib.set("glibc")
}
```

也可以只写 `target.set("linux-aarch64-glibc")` 或 `target.set("aarch64-linux-gnu")`。插件将规范化的三个字段作为任务输入。仅修改等价别名可以命中原来的 Gradle 任务结果和 KLIB 缓存。ABI 或 CPU 指令集要求变更会产生不同的输入。详见[目标选项](platforms.md#target-options)。

嵌入 API 可以传入 `Profile(targetArch = "aarch64", targetOS = "linux", targetLib = "glibc")` 或 `Profile(target = "linux-aarch64-glibc")`。`profile.target` 只保留调用者传入的组合写法，未指定时为 null。读取实际目标请使用 `profile.resolvedTarget` 的 `name`、`targetArch`、`targetOS`、`targetLib`、`zigTarget` 和 `zigCpu`。

在本仓库根目录执行以下命令。首次配置需可解析插件依赖。

```sh
./gradlew -p examples/gradle assemble --configuration-cache --build-cache
./gradlew -p examples/gradle assemble --configuration-cache --build-cache
./gradlew -p examples/gradle clean assemble --configuration-cache --build-cache
```

实测重复调用返回 `UP-TO-DATE`，清理后恢复为 `FROM-CACHE`。[Gradle TestKit](../tools/gradle-plugin/src/test/kotlin/org/kzig/gradle/ConsumerTest.kt) 在路径包含空格的独立项目中修改依赖源码并注入内部声明越界访问，校验重新编译和旧文件保留。

## 宿主与接口复核

编译工具以 JDK 21 构建。在本机 JDK 25 的对照中，Kotlin 的快速 JAR 文件系统触发了 `Unsafe.invokeCleaner` 的弃用通知。JDK 25 起采用常规 JAR 读取器。对同一综合示例比较了 Zig、头文件和提示索引，结果与 JDK 21 一致。没有关闭 JVM 警告。可选的编辑器插件另使用 SDK 对应的工具链。

完成 `checkNative` 后，可以执行 `python3 tests/native/headers.py --sanitize`。脚本用 C11 和 C++20 分别检查重复包含每份生成的头文件，再用 AddressSanitizer 和 UndefinedBehaviorSanitizer 编译 15 个 C 调用方，链接实际 ReleaseFast 目标文件。此检查需要提供相应工具，且只对 C 调用方做插桩。省略 `--sanitize` 则只检查头文件，`--stress` 使用 `checkGcStress` 的输出。见 `build/reports/kzig/headers.json` 和 `headers-stress.json`。

## IntelliJ IDEA 插件预览

[插件](../tools/intellij-plugin) 使用 [JetBrains 声明式内联提示接口](https://plugins.jetbrains.com/docs/intellij/inlay-hints.html)，面向 Kotlin K2 模式。它显示匹配构建的布局、传递的虚拟 `@CStruct`、约束来源、字段偏移、扫描槽、逃逸类别、跨函数传播路径与分配分析。它不修改源代码，不自动编译，也不改变 Kotlin 插件本身的类型检查。

没有指定 SDK 时，Gradle 不会包含 IDE 模块。使用本机 IDEA 2026.3 系列 SDK 和 JDK 25 编译此可选模块，编译器与其他工具仍使用 JDK 21。

```sh
./gradlew "-Pkzig.ideaHome=$HOME/Applications/IntelliJ IDEA.app/Contents" :tools:intellij-plugin:build
```

产物为 `tools/intellij-plugin/build/distributions/kzig-inlays-0.1.0-dev.zip`。本地 JetBrains Plugin Verifier 1.411 对 IU-263.7307.200 的离线复检结果为 `Compatible`。已用编译生成的索引测试读取、失效和提示渲染接口，未在日常使用的 IDE 中安装或实测视觉效果。

若使用 CLI，主动写到当前项目或模块的 `build/generated/kzig` 目录即可提供提示数据。

```sh
"$KZIG" compile tests/testData/inputs/Records.kt --emit-index -o build/generated/kzig/records.zig
```

`*.kzig.json` 使用模式 1，包含目标、源文件相对路径、归一化内容的 SHA-256、提示位置、类型布局、函数摘要和运行时能力。读取器只接受与当前文档路径及内容匹配的记录。若索引损坏、当前文件已编辑或同一份源文件匹配多个冲突的最终程序，提示会隐藏。插件缓存已解析的提示和源码摘要，最多 32 个索引，按索引文件长度合计不超过 16 MiB。这个上限不代表 JVM 对象的实际占用。缓存不保留源文件正文、编辑器或 PSI。文件身份、修改时间、长度变化或收到匹配的 IDEA 文件事件时重新读取索引。收到事件后只请求重新分析对应目录下已打开的本地 Kotlin 文件。

`runtimeTypes` 和 `interfaceIds` 给出本次编译的具体类型编号和接口编号。身份类的 `records[].objectLayout` 记录含头大小、对齐、数据起点、监视器位置和相对于对象起点的候选扫描偏移。原有的 `records[].size`、`fields` 和 `scan` 继续描述数据区。详见[单字引用与对象布局](types.md#object-header)。

每个函数的 `effects` 记录分配、可能传出的异常、显式等待、共享访问及无法验证的外部调用。`constraints` 保存函数自身及接口继承的限制。`requiresNonGc`、`requiresNonShared` 和 `requiresNonRoot` 保存留给调用者验证的条件。这些信息也会出现在效果提示的详情中。字段含义和调用示例见[函数效果与编译期约束](effects.md)。

### 依赖变更与索引有效期

部分特化在整函数分组后按需执行。`--dump-analysis` 中的 `region selection` 行和按需索引中的 `regionSelection` 显示筛选统计及跳过原因。需要比较全部模板时显式加上 `--analyze-regions`。`--profile-regions` 可以在不改变筛选模式的情况下测量按需分析。见[筛选条件与基准](demand-regions.md)。

`--partial-specialization` 启用纯标量区域提取，默认关闭。`--dump-analysis` 输出实际提取的辅助函数、区域号和调用者数量，`--emit-index` 中的 `extractedRegions` 记录对应的源位置和输入输出类型。见[部分特化](partial-specialization.md)。

`--analyze-regions` 配合 `--emit-index` 输出 `specializationRegions`，配合 `--dump-analysis` 输出区域输入、输出、依赖与估算。`--profile-regions` 单独计量区域分析耗时和线程分配量。详见[区域识别与成本估算](specialization-regions.md)。

`genericIR` 记录用户泛型在可达性过滤前的签名数、实际生成的函数体数和省去的实例化次数。`--dump-analysis` 中对应 `generic IR` 行。`functions[].symbol` 保留逻辑签名符号，`functions[].implementation` 指向最终实现。见[逻辑函数与物理函数](physical-functions.md)。

`genericDependencies` 按泛型声明记录直接、组合和转发依赖，并将具体的字段偏移、表示和调用目标关联到原始位置。`--dump-analysis` 可读出追踪结果，`--profile-generics` 单独测量耗时和线程分配量。字段定义和复跑方法见[泛型参数依赖追踪](generic-dependencies.md)。

布局提示中的字段使用实际物理路径，例如 `b.a.x`。`inlineDepths` 保存显式展平深度，默认递归用 `Int.MAX_VALUE` 表示。`generics` 记录各声明的边界和观测区间，`genericUses` 关联具体实参及使用位置，`functions[].implementation` 给出共享后实际发出的函数符号。详见[泛型边界和实现复用](layout-specialization.md)。

CLI 和 Gradle 在写入 `build/generated/kzig` 时，会为该模块目录下的源码附加 `projectPath`。它相对模块目录，完整拷贝工程后不需要重写。项目之外的源码和其他输出目录保留原先的模块逻辑路径。编译期符号、布局和 KLIB 单元仍按原先的逻辑路径处理。Gradle 的构建缓存键及 KLIB 输出验证记录会区分项目内的目录变更。

- 读取器优先核对打开文档的内容。对索引里已定位的其他源码，核对磁盘内容，按文件身份、修改时间与长度缓存成功结果。源码被删除、内容变化或无法读取时隐藏该候选。多个嵌套工程声明冲突的布局时也隐藏提示。
- 收到匹配的 Kotlin 文件保存、移动、重命名或删除事件后，清除该文件的验证状态，再请求重新分析模块中打开的 Kotlin 文件。写事件回调不访问磁盘。即使文件被等长改写、时间戳未变，收到事件也会重新检查。
- [两模块测试](../tools/intellij-plugin/src/test/java/org/kzig/idea/IndexReaderTest.java)中的 `Packet` 约束了依赖中的 `Header`。删除并保存 `Packet` 上的注解会使 `Header` 上的虚拟标记失效。还原内容或以新布局成功编译后，插件可重新匹配。
- 单个索引最多定位 512 个项目内源文件。单个磁盘依赖最多 8 MiB，单次核对每个候选的磁盘依赖合计最多 16 MiB。超过预算会隐藏该候选。查看[对照测量](experiments.md#index-reader)。
- 老索引和工程之外的源码只能按路径后缀和打开文档的摘要匹配。新增但尚未编入索引的文件、IDE 未上报且元数据不变的改写、被排除的构建目录事件及即时重绘仍有局限。插件显示最近成功构建的匹配快照，不主动运行编译器。

## 重复原生测试

若要查找偶发问题，在两轮原生验证通过后执行 `python3 tests/native/soak.py` 与 `python3 tests/native/soak.py --stress`。每轮按固定种子改变 11 个应用的启动次序，分别执行 Debug 与 ReleaseFast。默认 64 轮，每个配置共启动 1,408 次独立进程。计数见 `build/reports/kzig/soak.json` 和 `soak-stress.json`。种子只控制测试应用的次序，操作系统线程调度仍可能不同。
