package org.kzig.cli

import org.kzig.core.CompilationTarget
import org.kzig.core.GeneratedFile
import org.kzig.core.ZigComptimeOptions
import org.kzig.core.ZigOutput
import org.kzig.driver.publishArtifacts
import org.kzig.driver.prepareRuntime
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*

/** Build and link a direct application with the same target as its reflected Zig API. */
internal class NativeBuild(val command: String) {
    private val toolHome = Path(System.getenv("KZIG_TOOLCHAIN_HOME") ?: ".kzig").toAbsolutePath()
    private var optimization: String? = null
    private var libc = false
    private var pic = false
    private var cpu: String? = null
    private var compilerRt = false
    private var runtimeStats = command == "precompile-runtime"
    private val objects = mutableListOf<Path>()

    fun comptimeOptions() = ZigComptimeOptions(optimization ?: "Debug", cpu, libc, pic,
        ZigOutput.entries.firstOrNull { it.command == command } ?: ZigOutput.OBJECT)

    fun accept(arg: String, args: Iterator<String>): Boolean {
        when (arg) {
            "--runtime-stats" -> runtimeStats = true
            "-O" -> {
                require(optimization == null && args.hasNext()) { "expected one optimization mode after -O" }
                optimization = args.next().also {
                    require(it in setOf("Debug", "ReleaseSafe", "ReleaseFast", "ReleaseSmall")) { "invalid optimization mode '$it'" }
                }
            }
            "-fPIC" -> pic = true
            "-lc" -> libc = true
            "-fcompiler-rt" -> {
                require(command != "emit-bc") { "compiler-rt is linked after bitcode generation" }
                compilerRt = true
            }
            "--link" -> {
                require(command != "emit-bc" && args.hasNext()) { "--link requires a native build and a link input" }
                val path = Path(args.next()).toAbsolutePath()
                require(path.extension in setOf("o", "obj", "a", "lib", "so", "dylib") && path.isRegularFile()) {
                    "expected a compiled link input after --link"
                }
                objects.add(path)
            }
            else -> {
                if (!arg.startsWith("-mcpu=")) return false
                val value = arg.substringAfter('=')
                require(cpu == null && value.isNotBlank() && value.none { it.isWhitespace() || it.isISOControl() }) {
                    "expected one -mcpu=CPU option"
                }
                cpu = value
            }
        }
        return true
    }

    private fun invoke(args: List<String>, log: Path, err: PrintStream): Boolean {
        val builder = ProcessBuilder(args).redirectErrorStream(true).redirectOutput(log.toFile())
        builder.environment().putIfAbsent("ZIG_GLOBAL_CACHE_DIR", toolHome.resolve("cache").toString())
        builder.environment().putIfAbsent("ZIG_LOCAL_CACHE_DIR", toolHome.resolve("local").toString())
        val process = builder.start()
        val code = try {
            process.waitFor()
        } catch (ex: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("interrupted while running ${args.first()}", ex)
        }
        for (line in log.readLines()) {
            if (line.startsWith("kzig-runtime ") && !runtimeStats) continue
            err.println(line)
        }
        if (code != 0) err.println("kzig: ${Path(args.first()).name} failed with exit $code")
        return code == 0
    }

    // Zig can resolve named imports for MinGW. A cross MSVC link searches
    // for Windows SDK files even when the program uses no C runtime. Build
    // just the two system import libraries from Zig's bundled definitions.
    private fun windowsImports(
        target: CompilationTarget, zig: String, lib: Path, scratch: Path, log: Path, err: PrintStream,
    ): List<String>? {
        val libraries = listOf("kernel32", "ntdll")
        val machine = when (target.zigArch) {
            "aarch64" -> "arm64"
            "x86_64" -> "i386:x86-64"
            else -> null
        }
        if (machine == null || target.targetLib == "gcc" || java.io.File.separatorChar == '\\') {
            return libraries.map { "-l$it" }
        }
        val mingw = lib.resolve("libc/mingw")
        return libraries.map { name ->
            val definition = scratch.resolve("$name.def").toString()
            val output = scratch.resolve("$name.lib").toString()
            val preprocess = listOf(zig, "cc", "-E", "-P", "-x", "c", "-target", target.zigTarget,
                "-nostdinc", "-Wno-extra-tokens", "-I", mingw.resolve("def-include").toString(),
                mingw.resolve("lib-common/$name.def.in").toString(), "-o", definition)
            if (!invoke(preprocess, log, err)) return null
            if (!invoke(listOf(zig, "dlltool", "-m", machine, "-d", definition, "-l", output), log, err)) return null
            output
        }
    }

    fun execute(
        output: Path?, target: CompilationTarget, err: PrintStream,
        generated: List<GeneratedFile> = emptyList(), treeFile: Path? = null,
    ): Int {
        val destination = output?.toAbsolutePath()?.normalize()
        if (command != "precompile-runtime") {
            require(destination != null && destination.name.isNotEmpty() && !destination.isDirectory() &&
                destination.extension !in setOf("kt", "kza", "kzast", "zig")) { "expected a native output file" }
            require(destination !in objects.map { it.normalize() }) { "output cannot replace a link input" }
        }
        require(!libc || target.targetLib != "none") { "-lc conflicts with targetLib=none" }
        require(cpu == null || target.zigCpu == null || cpu == target.zigCpu) {
            "-mcpu conflicts with targetArch=${target.targetArch}"
        }

        val home = toolHome.resolve("toolchains/kzig-0.17.1")
        val windowsHost = java.io.File.separatorChar == '\\'
        val exe = if (windowsHost) ".exe" else ""
        val driver = System.getenv("KZIG_DRIVER")?.let { Path(it).toAbsolutePath() } ?: home.resolve("kzig-driver$exe")
        if (!driver.isRegularFile() || !driver.isExecutable()) {
            throw IOException("kzig-driver missing or not executable at $driver. Run python3 tools/native/prepare.py " +
                "(share/kzig/ast/prepare.py in the distribution) or set KZIG_DRIVER")
        }
        val zig = System.getenv("ZIG") ?: home.resolve("zig.path").takeIf { it.isRegularFile() }?.readText()?.trim() ?: "zig"
        val lib = System.getenv("ZIG_LIB_DIR")?.let(::Path)
            ?: Path(zig).parent?.resolve("lib")?.takeIf { it.resolve("std/std.zig").isRegularFile() }
            ?: home.resolve("lib.path").takeIf { it.isRegularFile() }?.readText()?.trim()?.let(::Path)
            ?: throw IOException("set ZIG_LIB_DIR to the Zig 0.17.1 lib directory")

        val scratch = Files.createTempDirectory("kzig-native-")
        try {
            val tree = treeFile?.toAbsolutePath() ?: run {
                for (module in generated.filter { it.name.endsWith(".zig") }) {
                    scratch.resolve(module.name).writeText(module.content)
                }
                val input = generated.single { it.name.endsWith(".kza") }
                scratch.resolve(input.name).also { it.writeText(input.content) }
            }
            val bc = scratch.resolve("module.bc")
            val binary = scratch.resolve("output")
            val log = scratch.resolve("diagnostics")
            val operation = if (command == "emit-bc") "build-obj" else command
            val runtime = prepareRuntime(tree, toolHome.resolve("runtime/0.17.1-kzig.driver.1"))
            if (runtimeStats) err.println("kzig-runtime module " + (runtime?.parent?.fileName ?: "none"))
            val common = buildList {
                add("-O")
                add(optimization ?: "Debug")
                if (target.zigTarget != "native") {
                    add("-target")
                    add(target.zigTarget)
                }
                (cpu ?: target.zigCpu)?.let { add("-mcpu=$it") }
                if (pic) add("-fPIC")
                if (libc) add("-lc")
                if (operation == "build-lib") add("-static")
            }
            // The standalone driver owns Sema, AIR and bitcode generation. LLVM
            // optimization, the target backend and the linker live in stock Zig.
            val flags = listOf("--zig-lib-dir", lib.toString(), "-fllvm", "-fno-emit-bin")
            if (command == "precompile-runtime") {
                if (runtime == null) return 0
                val warm = listOf(driver.toString(), "build-obj", runtime.toString()) + flags + common
                return if (invoke(warm, log, err)) 0 else 1
            }
            val lower = buildList {
                add(driver.toString())
                add(operation)
                addAll(flags)
                add("--verbose-llvm-bc=$bc")
                addAll(common)
                if (runtime == null) add(tree.toString()) else {
                    add("--dep")
                    add("kzig_runtime")
                    add("-Mroot=$tree")
                    add("-Mkzig_runtime=$runtime")
                }
            }
            if (!invoke(lower, log, err)) return 1
            if (!bc.isRegularFile() || bc.fileSize() == 0L) throw IOException("kzig-driver emitted no LLVM bitcode")
            val result = if (command == "emit-bc") bc else {
                val finish = buildList {
                    addAll(listOf(zig, operation, bc.toString()))
                    addAll(objects.map { it.toString() })
                    addAll(common)
                    // Bitcode loses the Windows import-library requests normally
                    // collected during Sema. Match Zig's own console link without libc.
                    val windows = target.targetOS == "windows" || (windowsHost && target.targetOS == "native")
                    if (windows && operation == "build-exe" && !libc) {
                        addAll(listOf("--subsystem", "console"))
                        addAll(windowsImports(target, zig, lib, scratch, log, err) ?: return 1)
                    }
                    if (compilerRt) add("-fcompiler-rt")
                    add("-femit-bin=$binary")
                }
                if (!invoke(finish, log, err)) return 1
                binary
            }
            if (!result.isRegularFile() || result.fileSize() == 0L) throw IOException("empty native artifact")
            val companions = generated.filterNot { it.name.endsWith(".kza") || it.name.endsWith(".zig") }
            checkNotNull(destination)
            publishArtifacts(destination.parent, companions, mapOf(destination.name to result))
            return 0
        } finally {
            Files.walk(scratch).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
