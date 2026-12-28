# K2 到 Zig 源码的独立实验

[项目首页](../README.md) · [M0 迁移任务](../TODO.md#m0) · [编译管线](architecture.md#pipeline)

## 结论与限制

本地实验使用 Kotlin Compiler Embeddable 2.5.0、JVM 前端环境和本地 Gradle 缓存。驱动自身运行在 JVM 上。样例在 FIR2IR 后交给自定义输出器，没有进入 JVM 专用降级和字节码生成。实验没有启动 Zig，也没有验证生成文件能否编译、链接或正确执行。

实验只处理一个输入文件、顶层函数、非空 `Int` 签名、单条返回表达式、部分整数运算和已知外部调用。`sample.CExport` 是样例注解。驱动中的签名检查只用于证明能在已解析 FIR 上增加诊断。它还没有解决自动解引用、对原有类型规则的修改、名称转义、复杂表达式求值顺序或完整的错误恢复。

| 用例 | 实验结果 | 迁移时保留的断言 |
|---|---|---|
| S01 | Sample.kt 生成 sample.zig | 一个外部声明、两个导出、回绕加法、调用和行号 |
| S02 | Arithmetic.kt 生成 arithmetic.zig | 嵌套减法、乘法和带类型的整数字面量 |
| S03 | Invalid.kt 在第 7 行第 16 列被拒绝 | kZig 的 FIR 签名检查报错，退出非零 |
| S04 | TypeError.kt 在第 7 行第 26 列被拒绝 | 保留 K2 原生类型错误，退出非零 |

## 复测这份快照

下文将实验源文件保留为 Markdown 代码块，避免依赖临时目录和机器绝对路径。以下命令从项目根目录提取到新的临时目录，再运行四个检查。需要 Python 3、JDK 和附录 `env.sh` 中列出的本地 Gradle 制品。脚本不会下载依赖，也不调用 Zig。

```sh
probe=$(mktemp -d)
python3 - "$probe" <<'PY'
from pathlib import Path
import re, sys
out = Path(sys.argv[1])
doc = Path("docs/prototype.md").read_text(encoding="utf-8")
files = re.findall(r"^### ([A-Za-z]+\.(?:kt|zig|sh))\n\n\x60{3}\w+\n(.*?)^\x60{3}$", doc, re.M | re.S)
assert len(files) == len(dict(files)) == 11
for name, body in files:
    (out / name).write_text(body, encoding="utf-8")
PY
(cd "$probe" && sh verify.sh)
```

复测会在提取目录构建单独的 `driver.jar`，另在临时目录保存日志与 IR 转储。正式工程的验收独立进行，详见[验收矩阵](validation.md#source)。

## 两组源码基准与两组诊断输入

### Sample.kt

```kotlin
package sample

@Target(AnnotationTarget.FUNCTION)
annotation class CExport

external fun c_twice(x: Int): Int

@CExport
fun kt_add(a: Int, b: Int): Int = a + b

@CExport
fun kt_call_c(x: Int): Int = c_twice(x)
```

### sample.zig

```zig
// Sample.kt:6
extern fn c_twice(x: i32) i32;

// Sample.kt:9
export fn kt_add(a: i32, b: i32) i32 {
    return (a +% b);
}

// Sample.kt:12
export fn kt_call_c(x: i32) i32 {
    return c_twice(x);
}
```

### Arithmetic.kt

```kotlin
package sample

@Target(AnnotationTarget.FUNCTION)
annotation class CExport

@CExport
fun affine(first: Int, second: Int): Int = (first - second) * 3
```

### arithmetic.zig

```zig
// Arithmetic.kt:7
export fn affine(first: i32, second: i32) i32 {
    return ((first -% second) *% @as(i32, 3));
}
```

### Invalid.kt

```kotlin
package sample

@Target(AnnotationTarget.FUNCTION)
annotation class CExport

@CExport
fun invalid(x: Long): Int = 1
```

### TypeError.kt

```kotlin
package sample

@Target(AnnotationTarget.FUNCTION)
annotation class CExport

@CExport
fun wrong(x: Int): Int = "not an int"
```

## 附录 · 实验驱动与离线脚本

<details>
<summary>展开 Kotlin 驱动、依赖版本与复测脚本</summary>

### Driver.kt

```kotlin
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class, org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class)

import java.io.File
import org.jetbrains.kotlin.backend.common.phaser.then
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.*
import org.jetbrains.kotlin.cli.pipeline.*
import org.jetbrains.kotlin.cli.pipeline.jvm.*
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.types.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.util.PerformanceManagerImpl
import kotlin.system.exitProcess

// One-file proof of concept. Keep the stock K2 diagnostics and add a
// target-specific check on resolved FIR before the FIR-to-IR conversion.
private class CheckSignatures(private val diagnostics: MessageCollector) : PipelinePhase<JvmFrontendPipelineArtifact, JvmFrontendPipelineArtifact>("CheckSignatures") {
    override fun executePhase(input: JvmFrontendPipelineArtifact): JvmFrontendPipelineArtifact? {
        var bad = false
        for (module in input.frontendOutput.outputs) for (file in module.fir) {
            for (f in file.declarations.filterIsInstance<FirNamedFunction>()) {
                val signature = f.valueParameters.map { it.returnTypeRef } + f.returnTypeRef
                for (type in signature) {
                    if (!type.coneType.isInt || type.coneType.isMarkedNullable) {
                        val offset = type.source?.startOffset ?: f.source!!.startOffset
                        val (line, col) = file.sourceFileLinesMapping!!.getLineAndColumnByOffset(offset)
                        diagnostics.report(
                            CompilerMessageSeverity.ERROR,
                            "kZig FIR: expected non-null Int in ${f.name}",
                            CompilerMessageLocation.create(file.sourceFile?.path ?: file.name, line+1, col+1, null)
                        )
                        bad = true
                    }
                }
            }
        }
        return if (bad) null else input
    }
}

// Tiny source backend for flat i32 signatures, expression returns and external calls.
private class Emit(private val output: File) : PipelinePhase<JvmFir2IrPipelineArtifact, JvmFir2IrPipelineArtifact>("EmitZig") {
    private val export = FqName("sample.CExport")
    private val operators = mapOf("plus" to "+%", "minus" to "-%", "times" to "*%")
    private fun expr(e: IrExpression): String = when (e) {
        is IrGetValue -> e.symbol.owner.name.asString()
        is IrConst -> "@as(i32, ${e.value as Int})"
        is IrCall -> {
            val f = e.symbol.owner
            val args = e.arguments.map { expr(requireNotNull(it)) }
            val name = f.name.asString()
            val op = operators[name]
            when {
                op != null && (f.parent as? IrClass)?.fqNameWhenAvailable == FqName("kotlin.Int") &&
                    args.size == 2 -> "(${args[0]} $op ${args[1]})"
                f.parent is IrFile && (f.isExternal || f.hasAnnotation(export)) ->
                    "$name(${args.joinToString()})"
                else -> error("Unsupported call: ${f.fqNameWhenAvailable}")
            }
        }
        else -> error("Unsupported IR: ${e.dump()}")
    }

    private fun emitFile(file: IrFile): String = buildString {
        val functions = file.declarations.filterIsInstance<IrSimpleFunction>()
        require(functions.distinctBy { it.name }.size == functions.size) { "Duplicate C function name" }
        for (f in functions) {
            require(f.isExternal || f.hasAnnotation(export)) { "Expected @CExport or external fun" }
            val args = f.parameters.joinToString { "${it.name}: i32" }
            val sig = "fn ${f.name}($args) i32"
            val line = file.fileEntry.getLineNumber(f.startOffset) + 1
            appendLine("// ${File(file.fileEntry.name).name}:$line")
            if (f.isExternal) {
                appendLine("extern $sig;")
            } else {
                val ret = (f.body as IrBlockBody).statements.single() as IrReturn
                appendLine("export $sig {")
                appendLine("    return ${expr(ret.value)};")
                appendLine("}")
            }
            appendLine()
        }
    }

    override fun executePhase(input: JvmFir2IrPipelineArtifact): JvmFir2IrPipelineArtifact? {
        val module = input.result.irModuleFragment
        val source = emitFile(module.files.single())
        File(output.path + ".ir").writeText(module.dump())
        output.writeText(source.trimEnd() + "\n")
        return input
    }
}

private class Driver(private val output: File, private val diagnostics: MessageCollector) : AbstractCliPipeline<K2JVMCompilerArguments>() {
    override val defaultPerformanceManager = PerformanceManagerImpl(JvmPlatforms.defaultJvmPlatform, "kZig probe")
    override fun createCompoundPhase(arguments: K2JVMCompilerArguments) =
        JvmConfigurationPipelinePhase then
        JvmFrontendPipelinePhase then
        CheckSignatures(diagnostics) then
        JvmFir2IrPipelinePhase then
        Emit(output)
}

fun main(args: Array<String>) {
    require(args.size == 3) { "expected stdlib, input.kt, output.zig" }
    val cli = K2JVMCompilerArguments().apply {
        noStdlib = true
        noReflect = true
        classpath = args[0]
        freeArgs = listOf(args[1])
        moduleName = "kzig_probe"
    }
    val messages = PrintingMessageCollector(System.err, MessageRenderer.PLAIN_RELATIVE_PATHS, false)
    val output = File(args[2])
    require(!output.exists() && !File(output.path + ".ir").exists()) { "Use a fresh output path" }
    val code = Driver(output, messages).execute(cli, Services.EMPTY, messages)
    exitProcess(if (code == ExitCode.OK && !messages.hasErrors() && output.isFile) 0 else 1)
}
```

### env.sh

```sh
set -eu
cd "$(dirname "$0")"
base="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
jar_path() {
  for f in "$base/$1/$2/$3"/*/"$2-$3.jar"; do
    if test -f "$f"; then printf '%s' "$f"; return 0; fi
  done
  echo "missing $1:$2:$3 in Gradle cache" >&2
  return 1
}
version=2.5.0
stdlib="$(jar_path org.jetbrains.kotlin kotlin-stdlib "$version")"
cp="$stdlib"
for a in kotlin-compiler-embeddable kotlin-build-tools-api kotlin-daemon-embeddable; do
    cp="$cp:$(jar_path org.jetbrains.kotlin "$a" "$version")"
done
cp="$cp:$(jar_path org.jetbrains.kotlin kotlin-reflect 1.6.10)"
cp="$cp:$(jar_path org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.8.0)"
cp="$cp:$(jar_path org.jetbrains annotations 13.0)"
```

### build.sh

```sh
#!/bin/sh
. "$(dirname "$0")/env.sh"
java -cp "$cp" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp "$cp" -d driver.jar Driver.kt
```

### emit.sh

```sh
#!/bin/sh
. "$(dirname "$0")/env.sh"
java -cp "driver.jar:$cp" DriverKt "$stdlib" "$@"
```

### verify.sh

```sh
#!/bin/sh
set -eu
cd "$(dirname "$0")"
scratch=$(mktemp -d "${TMPDIR:-/tmp}/kzig-check.XXXXXX")
echo "Output directory: $scratch"
sh build.sh > "$scratch/build.log" 2>&1 || { cat "$scratch/build.log"; exit 1; }
check_emit() {
    sh emit.sh "$1.kt" "$scratch/$2.zig" > "$scratch/$2.log" 2>&1 || { cat "$scratch/$2.log"; exit 1; }
    diff -u "$2.zig" "$scratch/$2.zig"
    test -s "$scratch/$2.zig.ir"
    echo "PASS: $1.kt -> $2.zig"
}
check_error() {
    if sh emit.sh "$1.kt" "$scratch/$1.zig" > "$scratch/$1.log" 2>&1; then
        echo "Expected diagnostic for $1.kt"; exit 1
    fi
    test ! -e "$scratch/$1.zig"
    test ! -e "$scratch/$1.zig.ir"
    grep -F "$2" "$scratch/$1.log" || { cat "$scratch/$1.log"; exit 1; }
    echo "PASS: $1.kt was rejected"
}
check_emit Sample sample
check_emit Arithmetic arithmetic
check_error Invalid 'Invalid.kt:7:16: error: kZig FIR'
check_error TypeError 'TypeError.kt:7:26: error: return type mismatch'
```

</details>
