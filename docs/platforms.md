# 平台复测

[首页](../README.md) · [里程碑](../TODO.md#m8) · [本机结果](progress.md#m8)

## 工具链

主机使用 JDK 21、Gradle Wrapper 9.7.1 和 Kotlin 2.5.0。外部测试使用 Python 3、C 编译器和 [Zig 0.17.1](https://ziglang.org/download/)。本页记录源码路径的复测，[直接构建](direct.md)另有对象格式检查和固件、裸机启动记录。以下命令从仓库根目录执行。

```sh
./gradlew check :tools:cli:installDist
export KZIG="$PWD/tools/cli/build/install/kzig/bin/kzig"
export ZIG=zig
python3 tests/native/run.py
KZIG_GC_STRESS=1 python3 tests/native/run.py
python3 tests/platform/run.py
```

`ZIG` 可以设置成绝对路径。当前工作区中存在本次验证使用的项目本地缓存，可将它设为 `"$PWD/.kzig/toolchains/zig-aarch64-macos-0.17.1/zig"`。其他机器需要自行提供对应宿主版本。缓存和构建输出均不参与源码分发。

<a id="target-options"></a>

## 选择目标

每次编译只产生一个目标程序。可以分别填写三个参数，也可以用 `--target` 给出组合名称。一次编译不能混用两种形式。CLI 同时支持等号与空格，参数值忽略大小写。

| 选项 | 取值和别名 | 省略时 |
|---|---|---|
| `--targetArch` 或 `--target-arch` | `x86_64` / `amd64`、`aarch64` / `arm64`、`armv8a`、`native` | `native` |
| `--targetOS`、`--targetOs` 或 `--target-os` | `linux`、`windows`、`macos`、`uefi`、`freestanding`、`native` | `native` |
| `--targetLib` 或 `--target-lib` | 由下面的目标环境决定 | `auto` |

`native` 交给编译生成源码的 Zig 工具链决定。kZig 不会从运行 JVM 的计算机推断目标。仅指定操作系统或架构时，另一项可保留 `native`。显式指定系统库需要同时选择操作系统。当前布局仅支持 64 位。多架构构建用 `--next` 分开多个任务，每组各有自己的 `-o` 和目标参数。

### 系统库与 ABI 环境

| targetOS | targetLib 取值 | 示例 | Zig 的 `-target` |
|---|---|---|---|
| linux | `glibc` / `gnu`、`musl`、`none`、`auto` | `linux-aarch64-glibc` | `aarch64-linux-gnu` |
| linux | 同上 | `linux-amd64-musl` | `x86_64-linux-musl` |
| windows | `msvc`、`gcc` / `mingw` / `gnu`、`auto` | `windows-amd64-gcc` | `x86_64-windows-gnu` |
| windows | 同上 | `windows-aarch64-msvc` | `aarch64-windows-msvc` |
| macos | `system` / `libSystem` | `macos-arm64-system` | `aarch64-macos` |
| uefi | `none` | `UEFI-amd64-none` | `x86_64-uefi` |
| freestanding | `none` | `freestanding-arm64-none` | `aarch64-freestanding` |

- `auto` 在 Linux 和 Windows 上省略 ABI 后缀，延续两段目标名的行为。在 macOS 上解析为 `system`，在 UEFI 和 freestanding 上解析为 `none`。
- `gcc` 是 Windows MinGW/GNU 环境的别名。Linux 上仅凭 GCC 无法确定 libc，需选择具体环境或 `auto`。选择目标本身不会启动外部编译器。[计算型 Zig 签名](zig-projections.md)和原生构建会使用目标配置调用 Zig。
- `targetLib` 描述目标使用的库环境。它与 kZig 的 Runtime 开关、额外链接的业务库和实际编译器驱动分别配置。选择 `glibc` 或 `musl` 会检查 Zig ABI，是否需要链接 libc 由实际代码和构建命令决定。`none` 会拒绝在这份 Zig 源码的编译步骤上使用 `-lc`。独立目标文件随后交给外部链接器时，最终依赖仍由调用方控制。
- UEFI 使用 Zig 的 `msvc` ABI 标记，同时不依赖系统 C 运行库。macOS 的 Zig ABI 标记为 `none`，使用系统库。这两个例子说明了平台、库环境与 Zig ABI 需要分开处理。

### 组合名称与 CPU

`--target` 接受 `OS-ARCH[-LIB]` 和 `ARCH-OS[-LIB]`。还识别指定的厂商形式，包括 `aarch64-unknown-linux-gnu`、`x86_64-pc-windows-msvc`、`x86_64-w64-mingw32` 和 `aarch64-apple-darwin`。不认识的厂商、版本后缀和不兼容的组合会产生诊断，编译器不会丢弃多余的分段。

`armv8a` 在 kZig 中表示采用 AArch64 执行状态并显式要求 Armv8-A 指令集。它保留独立的 kZig 目标名与缓存键。下例编译时，Zig 需要看到 `v8a` 特征。可以传入 `-mcpu=generic+v8a`，也可以选用提供该特征的具体 CPU。

```sh
"$KZIG" compile tests/testData/inputs/Sample.kt --targetOs=linux --targetArch=armv8a --targetLib=glibc \
  --emit-index --dump-capabilities -o build/v8.zig
"$ZIG" build-obj build/v8.zig -target aarch64-linux-gnu -mcpu=generic+v8a -femit-bin=build/v8.o
```

```text
target=armv8a-linux-gnu
targetArch=armv8a
targetOS=linux
targetLib=glibc
zigTarget=aarch64-linux-gnu
zigCpu=generic+v8a
runtime=none
```

不带 CPU 要求时省略 `zigCpu`。`--emit-index` 也包含这些目标字段。具名目标的 Zig 源码会核对明确指定的架构、系统、ABI 和 CPU 特征。`--target native` 保留默认行为。

`./gradlew checkTargets` 调用[跨目标测试](../tests/platform/targets.py)，按三种架构设置和十种系统库组合生成 30 份最小 C 互操作目标文件。它检查 ELF、COFF 或 Mach-O 的文件头和机器架构，并运行 6 个错误配置用例。结果在 `build/targets/matrix.csv`。这组验证到目标文件为止，下面另列可执行程序与实际引导的覆盖范围。

## 平台与实际覆盖

| 目标 | 生成源码 | 编译 | 链接 | 运行环境与验收 |
|---|---|---|---|---|
| aarch64-macos | 通过 | 通过 | 通过 | 本机 C 双向互调、内存与并发测试、标准输出 |
| x86_64-uefi | 通过 | 通过 | 通过 | QEMU q35 / EDK2，打印 `KZIG_UEFI_OK 42` |
| aarch64-uefi | 通过 | 通过 | 通过 | QEMU virt / EDK2，打印 `KZIG_UEFI_OK 42` |
| aarch64-freestanding | 通过 | 通过 | 通过 | QEMU virt / Cortex-A72，串口打印 `KZIG_BARE_OK 42` |

两份 EFI 应用均为 2,560 字节。固件测试分别使用 `amd64` 和 `armv8a` 两种架构设置，裸机测试使用 `freestanding-aarch64-none`。测试也核对了 PE 架构、EFI application 子系统和 AArch64 ELF 入口 `0x40080000`。这些数据仅覆盖附带的最小例程，未验证实机、完整操作系统服务或固件上的 GC。显式目标会在 Zig 源码中生成编译期架构、OS 和可选 ABI 检查。`--target native` 默认使用编译该 Zig 文件的主机。

此外，`checkCorePlatforms` 使用 [Core 数值示例](../examples/core/Core.kt) 与两个[设备入口](../tests/platform/sdk-core)构建同样三种镜像。传入 `-Pkzig.boot=true` 时，结果单独保存到 `build/platform-core`。UEFI 返回池内数据，裸机读取板级内存，再由旋转、置位计数和最大值运算得到 42。AArch64 的整数置位计数可以使用 SIMD 指令，QEMU virt 的 EL1 启动代码已在进入 kZig 前启用相应访问。

`checkIsolatedPlatforms` 运行第三组[严格区域测试](../tests/platform/sdk-core/isolated/Core.kt)，结果位于 `build/platform-isolated`。它在 4 KiB 栈上缓冲区中执行数组复制、过滤、求和、UTF-16 切片和希腊字母转换。应用不启用 GC，也不需要宿主页分配器。裸机使用 `-mcpu=generic+strict_align -fcompiler-rt` 构造 Zig 目标，C 提供方使用 `-mstrict-align`。没有启用地址转换的 QEMU virt 板上，未对齐的 128 位加载会触发数据访问异常。`memcpy`、`memset` 由工具链提供。

[EFI 程序](../examples/uefi/Firmware.kt) 通过 [UEFI 适配器](../runtime/platform/uefi.zig) 获取系统表版本，用固件分配并归还 128 字节池，得到结果 42 后返回成功状态。[裸机程序](../examples/freestanding/Kernel.kt) 由[启动代码](../runtime/platform/virt-aarch64/start.S)、[链接脚本](../runtime/platform/virt-aarch64/link.ld) 和[板级服务](../runtime/platform/virt-aarch64/provider.c) 提供栈、缓冲区、失败处理和串口。省略该提供者会报告缺少 `kz_alloc`。在另一架构上使用已指定目标的 Zig 文件会被拒绝。

## QEMU 引导

`python3 tests/platform/run.py --boot` 使用 [QEMU](https://www.qemu.org/download/) 的 TCG 执行三个镜像，关闭网络、图形和监视器。只挂载测试镜像和独立变量副本，无需宿主虚拟化权限。脚本记录到 `build/platform/commands.log` 和各目标串口日志。见到预期字符串后停止测试来宾，单次超时 60 秒。

脚本默认查找 `.kzig/qemu/bin` 和 `.kzig/qemu/share/qemu`，若本地没有可执行文件则使用 PATH。在其他安装上可设置 `QEMU_ROOT`、`QEMU_DATA` 或 `QEMU_AARCH64`、`QEMU_X86_64`。不同发行版的固件可通过 `EDK2_X86_64_CODE`、`EDK2_X86_64_VARS`、`EDK2_AARCH64_CODE` 和 `EDK2_AARCH64_VARS` 指定。需要匹配的固件与变量模板。

本次使用[Homebrew 的 QEMU 11.2.0](https://formulae.brew.sh/formula/qemu) 二进制包。其 x86_64 描述文件引用的 `edk2-i386-vars.fd` 未随包提供。用全空白的镜像时，EDK2 在变量区校验处停止，尚未进入应用。改用 [QEMU v10.2.0 的变量模板](https://github.com/qemu/qemu/blob/v10.2.0/pc-bios/edk2-i386-vars.fd.bz2) 后通过。解压后的模板为 540,672 B，SHA-256 为 `5d2ac383371b408398accee7ec27c8c09ea5b74a0de0ceea6513388b15be5d1e`。每次用副本启动，保留原模板。

## P01–P03 裁剪对照

运行 `python3 tests/platform/profiles.py`。三种程序通过同一 C 入口计算 `compute(40) == 42` 和 `compute(-2) == 0`。脚本记录可达能力、未解析符号和实际二进制依赖。在 macOS arm64、ReleaseFast 下的一次[实测](measurements/profiles-20261227.csv)如下。文件字节数包含工具链和格式开销。

| 输入 | 裁剪条件 | 目标文件字节 | 可执行文件字节 | 未解析符号数 |
|---|---|---:|---:|---:|
| [Scalar](../examples/profiles/Scalar.kt) | 无标准库、无运行时、无 GC、无异常、单线程 | 2,528 | 17,264 | 0 |
| [Region](../examples/profiles/Region.kt) | 无标准库、无 GC、单线程、宿主提供分配器 | 29,688 | 51,584 | 0 |
| [Managed](../examples/profiles/Managed.kt) | 无标准库，保留本地 GC 和异常 | 228,424 | 69,664 | 6 |

[分配器适配](../runtime/platform/allocator.zig) 支持宿主根模块提供 `kzig_platform_allocator`。区域例程使用[固定缓冲区](../tests/platform/provider.zig)，并核对分配器实际被调用。第一次托管对照有 7 个未解析符号，其中包含共享堆锁引入的 `sched_yield`。按目标能力折叠该路径后降至 6 个。`--nostd` 管理目标 kZig 标准库，宿主仍需 K2 和 JVM，Zig 支持代码仍可使用编译期工具及目标平台服务。

## 六种桌面和服务器目标

[同一个程序](../tests/platform/Hosted.kt) 同时使用进程参数、文本转整数、可空嵌套记录、C 布局和显式 GC。[构建脚本](../tests/platform/hosted.py) 用 `ReleaseSmall` 交叉链接，解析 Mach-O、ELF 或 PE 头部检查 CPU 和目标格式。六个目标的编译期布局断言均通过。Frame、Request、Pairing 的尺寸分别为 24、56、72 B。Pairing 的潜在引用位于偏移 24，只有存在的字段才会扫描。

```sh
./gradlew checkHosted
./gradlew checkHosted -Pkzig.linuxBoot=true -Pkzig.rosetta=true
```

首行只在本机原生架构上执行程序，其他目标做编译与链接。第二行在本次 Apple Silicon 环境额外启用已安装的 Rosetta 和两个 Linux 来宾。也可以给 `verifyKZig` 附加这两个选项。`-Pkzig.boot=true` 另行控制 UEFI 和裸机测试。详见[实测结果](measurements/hosted-20261227.csv)。两个 Windows 可执行文件只检查了链接和格式。

Linux 测试从用户给定的内核启动。脚本不联网。将 `KZIG_LINUX_AARCH64` 和 `KZIG_LINUX_X86_64` 指向支持内存盘、串口和 ELF 的内核。默认位置为 `.kzig/kernels/{aarch64,x86_64}-virt`。AArch64 支持未压缩 Image 或 gzip 格式的 EFI zboot 包装。此次使用 Alpine 3.23 的 [AArch64](https://dl-cdn.alpinelinux.org/alpine/v3.23/releases/aarch64/netboot/) 与 [x86_64](https://dl-cdn.alpinelinux.org/alpine/v3.23/releases/x86_64/netboot/) 目录中的 `vmlinuz-virt`。以下为实际下载文件的 SHA-256，镜像站更新可能改变文件内容。

| 架构 | SHA-256 |
|---|---|
| AArch64 | `4ac63d06e6cf5820905ffa7741292cfbe90fb0cf1edba4c42e871f6daf699437` |
| x86_64 | `0c41150f2c75a1edf0456ffeb54880837fd9cba86cbf3a351c4a1c94b6ab7978` |

内存盘只有[测试入口](../tests/platform/linux-init.c)、可执行文件和控制台设备。入口用 fork、exec 和 waitpid 逐个校验标准输出、进程状态和 C 断言。来宾有两颗虚拟 CPU，禁用网络，不挂载宿主目录。结果保存在 `build/hosted/*-linux.log`。内核、固件、模拟器都不进入 kZig 发行包。

<a id="glibc"></a>

## AArch64 动态 glibc 与静态 musl 对照

使用已准备的 AArch64 Linux 内核、QEMU 和 AArch64 glibc 运行库，可以在独立来宾中核对 `linux-aarch64-glibc` 的实际链接结果。这是可选的离线检查，默认 `checkHosted` 仍然只需要静态 musl 程序。脚本不安装运行库。

```sh
python3 tests/platform/target_libs.py --glibc-dir /path/to/aarch64-linux-gnu/lib
```

[测试脚本](../tests/platform/target_libs.py)只从给定目录读取 `ld-linux-aarch64.so.1`、`libc.so.6` 和 `libpthread.so.0`。本机验证使用 [Debian 的 libc6-arm64-cross 2.41-11cross1](https://packages.debian.org/trixie/all/libc6-arm64-cross/download)，包的 SHA-256 为 `82cd3a0c6754d36cb5a7acbd9fa64c38080a681608c41165736dc88438acfc71`，所需文件在包内 `usr/aarch64-linux-gnu/lib/`。这些外部二进制文件不进入 kZig 发行包。

同一个 [C 调用方](../tests/native/caller.c)及 [kZig 程序](../tests/testData/inputs/Sample.kt)分别通过 glibc 动态链接和 musl 静态链接。脚本检查 ELF 解释器，再把两个程序连同一份按三项参数生成的[托管程序](../tests/platform/Hosted.kt)放入内存盘。来宾逐个检查退出状态和输出，托管程序分别使用默认值和全角数字运行。串口记录和四次进程校验结果见 `build/target-libs/glibc.log` 和 `build/target-libs/results.json`。

<a id="isolation"></a>

## 组合压力测试

[并发隔离程序](../examples/isolation/Isolation.kt)只接收整数参数。节点数为 1 到 1,024，线程数为 0 到 64，轮数至少为 1。省略时分别为 17、4、5。节点上限由这个示例的容量预算选定。程序要求第 `i` 个工作线程返回 `40 + i`，每轮原子汇总、顺序求和及公式 `40 * n + n * (n - 1) / 2` 三者一致，并检查每轮结束后的共享对象存活数为零。

```sh
python3 tests/platform/isolation.py
python3 tests/platform/isolation.py --rosetta --linux-boot
```

第二条包含第一条的全部本机用例。两个开关分别需要可用的 Rosetta 及上文的两组 Linux 模拟器和内核。该[独立脚本](../tests/platform/isolation.py)在 `verifyKZig` 的常规验收之外运行。结果写入 `build/isolation/results.csv`。本机耗时包含进程启动，Linux 来宾只核对结果。默认参数和非法边界的单独检查记录在 `commands.log`。所有测试都打开异常位置记录。

- 本机分别编译普通版和强制本地 GC 版，再各自运行 Debug 和 ReleaseFast。每组测试 11 种规模，另验默认参数与 5 种非法参数。线程为 0 时会校验空结果。
- Rosetta 使用 ReleaseSafe 和强制 GC，执行 5 种规模。两种 Linux 来宾各使用相同参数验证默认链接和显式 `-static -lc` 的版本。每个来宾的[独立入口](../tests/platform/isolation-init.c)等待子进程，检查退出状态。主机按顺序核对串口中的 10 行结果。
- 该测试验证给定执行中的对象、计数和清理行为。线程之间没有共享写入普通图字段。调度次序由宿主或来宾控制，不能据此推断任意并发程序的安全性或最坏暂停时间。
