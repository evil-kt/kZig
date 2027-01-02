package org.kzig.frontend

import org.kzig.core.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.*

/** Zig is the sole evaluator. Perform semantic analysis for the
 * target, including its builtin module, without executing a target program. */
internal fun reflectZig(
    scanner: ZigScanner, file: String, modules: List<GeneratedFile>,
    target: CompilationTarget, settings: ZigComptimeOptions,
): ZigHeader {
    val source = scanner.source
    fun fail(message: String): Nothing = invalid(source, 0, "Zig comptime: $message")
    if (scanner.surface.keys.any { !identifier.matches(it) }) fail("expected plain public identifiers")
    val roots = scanner.surface.keys.joinToString { "\"$it\"" }
    fun resource(name: String) = requireNotNull(ZigScanner::class.java.getResource("/kzig/$name.zig")).readText()
    val probe = resource("TypeGraph") + resource("zig_closure") + "\npub const ZigClosure = kzt_ZigClosure;\n" +
        "\ncomptime { Graph.describe(@import(\"$file\"), &.{$roots}); }\n" +
        if (settings.output == ZigOutput.EXECUTABLE) "pub fn main() void {}\n" else ""
    val scratch = Files.createTempDirectory("kzig-types-")
    val output = try {
        for (module in modules) scratch.resolve(module.name).writeText(module.content)
        val path = scratch.resolve("type_graph.zig")
        path.writeText(probe)
        val home = Path(System.getenv("KZIG_TOOLCHAIN_HOME") ?: ".kzig").toAbsolutePath()
        val zig = System.getenv("ZIG") ?: home.resolve("toolchains/kzig-0.17.1/zig.path")
            .takeIf { it.isRegularFile() }?.readText()?.trim() ?: "zig"
        val args = buildList {
            addAll(listOf(zig, settings.output.command, path.toString(), "-fno-emit-bin", "--color", "off",
                "-O", settings.optimization))
            if (settings.output == ZigOutput.LIBRARY) add("-static")
            System.getenv("ZIG_LIB_DIR")?.let { addAll(listOf("--zig-lib-dir", it)) }
            if (target.zigTarget != "native") addAll(listOf("-target", target.zigTarget))
            (settings.cpu ?: target.zigCpu)?.let { add("-mcpu=$it") }
            if (settings.libc) add("-lc")
            if (settings.pic) add("-fPIC")
        }
        val log = scratch.resolve("diagnostics")
        val builder = ProcessBuilder(args).redirectErrorStream(true).redirectOutput(log.toFile())
        builder.environment().putIfAbsent("ZIG_GLOBAL_CACHE_DIR", home.resolve("cache").toString())
        builder.environment().putIfAbsent("ZIG_LOCAL_CACHE_DIR", home.resolve("local").toString())
        val process = builder.start()
        try {
            if (!process.waitFor(90, TimeUnit.SECONDS)) fail("type evaluation timed out")
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
        if (log.fileSize() > 8 * 1024 * 1024) fail("type graph or diagnostics exceed 8 MiB")
        log.readText().replace("\r\n", "\n")
    } catch (e: IOException) {
        fail("cannot run the local Zig toolchain (set ZIG or KZIG_TOOLCHAIN_HOME): ${e.message}")
    } finally {
        scratch.toFile().deleteRecursively()
    }

    // @compileLog produces a deliberate diagnostic. Never accept partial
    // rows if another error, even a user-authored log, was encountered.
    val messages = output.substringBefore("Compile Log Output:")
    val errors = messages.lines().filter { "error:" in it }
    if (errors.size != 1 || !errors.single().endsWith("error: found compile log statement") ||
        "type_graph.zig:" !in errors.single()) {
        val reason = messages.replace(scratch.toString() + java.io.File.separator, "")
            .replace(file, source.path).trim().take(4000)
        val position = Regex(Regex.escape(source.path) + """:([0-9]+):([0-9]+): error:""").find(reason)
        if (position != null) {
            val (line, column) = position.destructured
            val site = SourceSpan(source.path, Position(line.toInt(), column.toInt()), module = source.module)
            throw CompilationError(Diagnostic(Stage.INPUT, "Zig comptime: $reason", site))
        }
        fail(reason.ifEmpty { "no type information from Zig" })
    }
    val rows = output.substringAfter("Compile Log Output:", "").lineSequence().filter { it.isNotBlank() }.map {
        val row = logLine.matchEntire(it.trim())?.groupValues?.get(1) ?: fail("unrecognized type graph row")
        row.split('|')
    }.toList()
    return try {
        ReflectedTypes(scanner, file, rows).header()
    } catch (e: IllegalArgumentException) {
        fail(e.message ?: "invalid type graph")
    } catch (_: IndexOutOfBoundsException) {
        fail("incomplete type graph")
    }
}

private val logLine = Regex("""@as\(\[\]const u8, "KZIG_TYPES_1\|([A-Za-z_0-9|:\-]+)"\[0\.\.[0-9]+]\)""")
