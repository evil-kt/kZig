package org.kzig.cli

import org.kzig.core.*
import org.kzig.driver.Compiler
import org.kzig.driver.readSources
import org.kzig.driver.publish
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.system.exitProcess

private const val HELP = """Usage: kzig compile <file.kt|folder>... [-o file.zig|folder] [--dump-fir] [--dump-ir]
       kzig stdlib [source-root] [-o core.klib] [--dump-sdk]
  stdlib        Build and read back a trusted SDK in isolation. By default use bundled sources.
                A custom source root must have common/ and actual/ subdirectories.
  --sdk=NAME    none, core (portable) or std (Core plus hosted services).
                If omitted, preserve the original intrinsic-only compiler behavior.
  --core-klib FILE  Use a locally built Core KLIB for this job.
  --dump-sdk    Show the SDK fingerprint and selected source signatures.
  --next        Compile an independent program in this JVM. Each job needs -o.
                Options reset between jobs. Stop at the first failure.
  --dep NAME=PATH  Compile a source dependency (file or directory). Repeatable.
  -o PATH       Atomically replace PATH after successful compilation.
                Without -o, write source to stdout unless a dump is requested.
  --emit-index  Write .kzig.json with source hashes, layout and effect hints (requires -o).
  --emit-header Write a sibling .h with C imports and exports (requires -o).
  --cache DIR   Verify, then reuse per-module KLIB files. Off by default.
  --target NAME  native (default), ARCH-OS[-LIB] or OS-ARCH[-LIB].
                Example: linux-aarch64-glibc, equivalent to aarch64-linux-gnu.
  Alternatively configure the axes with --option=value or --option value:
  --targetArch   amd64/x86_64, arm64/aarch64, armv8a, native (--target-arch).
  --targetOS     linux, windows, macos, uefi, freestanding, native (--targetOs, --target-os).
  --targetLib    auto, glibc, musl, gcc, msvc, system, none (--target-lib).
  --nostd        Reject dependencies on the target standard library.
  --no-runtime   Allow only programs without kZig runtime services.
  --no-gc        Reject managed allocations, including implicit ones.
  --no-exceptions  Reject paths requiring exception propagation.
  --single-threaded  Omit threading and reject shared access.
  --optimize-temporaries  Use proven stack slots or a per-invocation temporary arena.
  --experimental-tasks  Enable the thread-bound suspend-lambda experiment.
  --stack-traces  Record up to 16 Kotlin source sites on exceptional exits.
  --gc-stress    Collect at every eligible managed allocation.
  --dump-capabilities  Show reachable runtime requirements and the first path.
  --dump-analysis Print specialization, boxing and dispatch statistics.
  --dump-layout Print physical field offsets, layout constraints and reference scan offsets.
  --default-c-struct  Require C layout for all value records.
  --dump-fir    Print resolved Kotlin FIR to stdout.
  --dump-ir     Print Kotlin IR before target lowering to stdout.
  --version     Print the kZig and Kotlin compiler versions.
  -h, --help    Print this help.
"""

fun main(args: Array<String>) {
    exitProcess(runCli(args.toList()))
}

private fun Profile.targetOption(argument: String, arguments: Iterator<String>): Profile? {
    val option = argument.substringBefore('=')
    fun value(current: String?): String {
        require(current == null) { "duplicate target option '$option'" }
        val text = when {
            '=' in argument -> argument.substringAfter('=')
            arguments.hasNext() -> arguments.next()
            else -> null
        }
        require(!text.isNullOrBlank() && !text.startsWith("-")) { "expected a value after $option" }
        return text
    }
    return when (option) {
        "--target" -> copy(target = value(target))
        "--targetArch", "--target-arch" -> copy(targetArch = value(targetArch))
        "--targetOS", "--targetOs", "--target-os" -> copy(targetOS = value(targetOS))
        "--targetLib", "--target-lib" -> copy(targetLib = value(targetLib))
        else -> null
    }
}

internal fun runCli(
    args: List<String>,
    out: PrintStream = System.out,
    err: PrintStream = System.err,
    compiler: KZigCompiler = Compiler(),
): Int {
    if (args == listOf("--version")) {
        out.println(requireNotNull(Compiler::class.java.getResource("/kzig-version.txt")).readText().trim())
        return 0
    }
    if (args.isEmpty() || args.any { it == "-h" || it == "--help" }) {
        out.print(HELP)
        return if (args.isEmpty()) 2 else 0
    }
    return try {
        if (args.first() == "stdlib") {
            var root: Path? = null
            var destination: Path? = null
            var catalog = false
            val arguments = args.drop(1).iterator()
            while (arguments.hasNext()) {
                val arg = arguments.next()
                when (arg) {
                    "--dump-sdk" -> { require(!catalog) { "duplicate --dump-sdk" }; catalog = true }
                    "-o" -> {
                        require(destination == null && arguments.hasNext()) { "expected one .klib output path" }
                        destination = Path(arguments.next())
                        require(destination.name.endsWith(".klib")) { "expected a .klib output path" }
                    }
                    else -> {
                        require(!arg.startsWith("-") && root == null) { "expected an SDK source root or -o" }
                        root = Path(arg)
                    }
                }
            }
            out.println(Compiler().compileStdlib(root, destination, catalog))
            return 0
        }
        require(args.first() == "compile") { "expected 'compile' or 'stdlib'" }
        if ("--next" in args) {
            val boundaries = listOf(0) + args.indices.filter { args[it] == "--next" } + args.size
            val jobs = boundaries.zipWithNext { begin, end -> args.subList(begin + 1, end) }
            require(jobs.all { "-o" in it && it.lastOrNull() != "-o" }) { "expected an output path in every --next job" }
            for ((i, job) in jobs.withIndex()) {
                val code = runCli(listOf("compile") + job, out, err, compiler)
                if (code != 0) {
                    err.println("kzig: stopped at job ${i + 1} of ${jobs.size}")
                    return code
                }
            }
            return 0
        }
        var output: Path? = null
        var index = false
        var header = false
        var profile = Profile()
        var coreLibrary: String? = null
        var dumpSdk = false
        var dumpCapabilities = false
        var dumpAnalysis = false
        var dumpLayout = false
        var defaultCStruct = false
        var dumpFir = false
        var dumpIr = false
        var cache: String? = null
        val inputs = mutableListOf<Path>()
        val libraries = linkedMapOf<String, Path>()
        val arguments = args.drop(1).iterator()
        while (arguments.hasNext()) {
            val arg = arguments.next()
            when (arg) {
                "-o" -> {
                    require(output == null && arguments.hasNext()) { "expected one output path after -o" }
                    output = Path(arguments.next())
                    require(!output.name.endsWith(".kt")) { "expected a .zig output path or directory" }
                }
                "--dep" -> {
                    require(arguments.hasNext()) { "expected --dep NAME=PATH" }
                    val value = arguments.next()
                    val module = value.substringBefore('=')
                    val path = value.substringAfter('=', "")
                    require(module.isNotBlank() && module != "main" && path.isNotBlank() && module !in libraries) {
                        "expected a unique dependency --dep NAME=PATH"
                    }
                    libraries[module] = Path(path)
                }
                "--cache" -> {
                    require(cache == null && arguments.hasNext()) { "expected --cache DIR" }
                    cache = arguments.next()
                    require(cache.isNotBlank()) { "empty cache directory" }
                }
                "--emit-index" -> index = true
                "--emit-header" -> header = true
                "--dump-sdk" -> dumpSdk = true
                "--core-klib" -> {
                    require(coreLibrary == null && arguments.hasNext()) { "expected --core-klib FILE" }
                    coreLibrary = arguments.next()
                    require(coreLibrary.isNotBlank()) { "empty --core-klib file" }
                }
                "--nostd" -> profile = profile.copy(stdlib = false)
                "--no-runtime" -> profile = profile.copy(runtime = false)
                "--no-gc" -> profile = profile.copy(gc = false)
                "--no-exceptions" -> profile = profile.copy(exceptions = false)
                "--single-threaded" -> profile = profile.copy(threads = false)
                "--optimize-temporaries" -> profile = profile.copy(optimizeTemporaries = true)
                "--experimental-tasks" -> profile = profile.copy(experimentalTasks = true)
                "--stack-traces" -> profile = profile.copy(stackTraces = true)
                "--gc-stress" -> profile = profile.copy(gcStress = true)
                "--dump-capabilities" -> dumpCapabilities = true
                "--dump-analysis" -> dumpAnalysis = true
                "--dump-layout" -> dumpLayout = true
                "--default-c-struct" -> defaultCStruct = true
                "--dump-fir" -> dumpFir = true
                "--dump-ir" -> dumpIr = true
                else -> if (arg == "--sdk" || arg.startsWith("--sdk=")) {
                    require(profile.sdk == null) { "duplicate --sdk" }
                    val value = if (arg == "--sdk") {
                        require(arguments.hasNext()) { "expected --sdk NAME" }
                        arguments.next()
                    } else arg.substringAfter('=')
                    profile = profile.copy(sdk = Sdk.parse(value))
                } else if (arg.startsWith("--target")) {
                    profile = requireNotNull(profile.targetOption(arg, arguments)) { "unknown option '$arg'" }
                } else {
                    require(!arg.startsWith("-")) { "unknown option '$arg'" }
                    inputs.add(Path(arg))
                }
            }
        }
        require(!index || output != null) { "--emit-index requires -o" }
        require(!header || output != null) { "--emit-header requires -o" }
        require(inputs.isNotEmpty()) { "missing Kotlin source" }
        try {
            profile.resolvedTarget
        } catch (failure: CompilationError) {
            throw IllegalArgumentException(failure.diagnostic.message)
        }
        if (output != null && !output.name.endsWith(".zig")) output = output.resolve("main.zig")
        val indexDirectory = if (index) output?.toAbsolutePath()?.parent else null
        val sources = readSources(inputs, "main", indexDirectory) + libraries.flatMap { (module, path) ->
            readSources(listOf(path), module, indexDirectory)
        }
        val options = CompilerOptions(
            dumpFir, dumpIr, output?.name ?: "main.zig", emitHeader = header,
            cacheDirectory = cache, dumpLayout = dumpLayout, defaultCStruct = defaultCStruct, dumpAnalysis = dumpAnalysis,
            dumpCapabilities = dumpCapabilities, emitIndex = index, profile = profile,
            coreLibrary = coreLibrary, dumpSdk = dumpSdk,
        )
        val result = compiler.compile(CompilationRequest(sources, options, mapOf("main" to libraries.keys)))
        result.cacheEvents.forEach { err.println("kzig: cache $it") }
        result.diagnostics.forEach { err.println(it.render()) }
        result.dumps.forEach { (key, value) ->
            out.println("--- ${key.uppercase()} ---")
            out.println(value.trimEnd())
        }
        if (!result.success) return 1
        if (output != null) {
            publish(output.toAbsolutePath().parent, result.outputs)
        } else if (result.dumps.isEmpty()) {
            out.print(result.outputs.single().content)
        }
        0
    } catch (e: CompilationError) {
        err.println(e.diagnostic.render())
        1
    } catch (e: IllegalArgumentException) {
        err.println("kzig: ${e.message}\n$HELP")
        2
    } catch (e: IOException) {
        err.println("kzig: I/O error: ${e.message}")
        1
    }
}
