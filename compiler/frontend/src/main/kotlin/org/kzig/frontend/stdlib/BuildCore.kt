@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package org.kzig.frontend.stdlib

import org.jetbrains.kotlin.backend.common.phaser.then
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JSCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.*
import org.jetbrains.kotlin.cli.js.K2JSCompiler
import org.jetbrains.kotlin.cli.pipeline.*
import org.jetbrains.kotlin.cli.pipeline.web.*
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.name.FqName
import org.kzig.core.*
import org.kzig.frontend.coreZigHeaders
import org.kzig.frontend.cache.KlibAdapter
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*

/** This isolated compilation contains only SDK sources. The K2/JVM application
 * session never receives a friend path or permission to declare kotlin.*. */
object StdlibCompiler {
    fun build(directory: Path? = null): CoreLibrary {
        val sources = if (directory == null) CoreLibrary.load().inputs else readSources(directory)
        val inputs = (sources + coreZigHeaders.keys.associateBy { it.path }).toSortedMap()
        return inScratch { scratch ->
            val root = scratch.resolve("src")
            val paths = inputs.map { (relative, source) ->
                root.resolve(relative).apply { parentFile.mkdirs(); writeText(source.text) }.absolutePath to source
            }.toMap()
            val adapter = KlibAdapter(scratch)
            val output = scratch.resolve("out")
            val args = K2JSCompilerArguments().apply {
                moduleName = CORE_MODULE
                outputDir = output.absolutePath
                libraries = adapter.stdlib.absolutePath
                friendModules = libraries
                relativePathBases = arrayOf(root.absolutePath)
                irInlinerBeforeKlibSerialization = "disabled"
                allowKotlinPackage = true
                stdlibCompilation = true
                multiPlatform = true
                expectActualClasses = true
                companionBlocks = true
                collectionLiterals = true
                dontWarnOnErrorSuppression = true
                optIn = arrayOf("kotlin.ExperimentalMultiplatform", "kotlin.contracts.ExperimentalContracts",
                    "kotlin.ExperimentalUnsignedTypes", "kotlin.ExperimentalStdlibApi")
                commonSources = paths.filterValues { it.path.startsWith("common/") }.keys.toTypedArray()
                freeArgs = paths.keys.toList()
            }
            val messages = SdkMessages(paths)
            val phase = Namespace()
            val code = Pipeline(phase).execute(args, Services.EMPTY, messages)
            messages.firstError?.let { throw CompilationError(it) }
            if (code != ExitCode.OK) invalidSdk("K2 failed to compile the standard library ($code)")
            val compiled = output.resolve("$CORE_MODULE.klib")
            // Read the serialized IR, not the pre-actualization symbol table.
            val catalog = adapter.read(compiled, emptyList()) { files ->
                val linker = CoreLinker(files, inputs)
                if (linker.validate() != phase.count) invalidSdk("Core declaration count changed during serialization")
                linker.catalog()
            }
            CoreLibrary.pack(inputs, compiled, phase.count, catalog)
        }
    }

    private fun readSources(directory: Path): Map<String, SourceInput> {
        val root = directory.toAbsolutePath().normalize()
        val files = sortedMapOf<String, SourceInput>()
        for (layer in listOf("common", "actual")) {
            val folder = root.resolve(layer)
            if (!Files.isDirectory(folder)) invalidSdk("missing SDK directory '$folder'")
            Files.walk(folder).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".kt") && Files.isRegularFile(it) }.forEach {
                    val relative = root.relativize(it).toString().replace(File.separatorChar, '/')
                    files[relative] = SourceInput(relative, Files.readString(it), STDLIB_MODULE)
                }
            }
        }
        if (files.isEmpty()) invalidSdk("no SDK sources in '$directory'")
        return files
    }

    private class Pipeline(private val namespace: Namespace) : AbstractCliPipeline<K2JSCompilerArguments>() {
        override val defaultPerformanceManager = K2JSCompiler().defaultPerformanceManager
        override fun createCompoundPhase(arguments: K2JSCompilerArguments) =
            JsConfigurationPhase then WebFrontendPipelinePhase then WebFir2IrPipelinePhase then
                namespace then WebKlibInliningPipelinePhase then WebKlibSerializationPipelinePhase
    }

    /** Rename the IR package after K2 has checked and actualized the original
     * kotlin.* declarations. KLIB's linker also loads its own bootstrap stdlib. */
    private class Namespace : PipelinePhase<WebFir2IrPipelineArtifact, WebFir2IrPipelineArtifact>("CoreNamespace") {
        var count = 0
        override fun executePhase(input: WebFir2IrPipelineArtifact): WebFir2IrPipelineArtifact {
            for (file in input.result.irModuleFragment.files) {
                val original = file.packageFqName.asString()
                if (original != "kotlin" && !original.startsWith("kotlin.") && coreZigHeaders.values.none { it.pkg == original })
                    invalidSdk("invalid Core package '$original'")
                count += file.declarations.count { it is IrSimpleFunction && !it.isExternal || it is IrProperty && !it.isConst }
                file.packageFqName = FqName(CORE_PREFIX + original)
            }
            return input
        }
    }
}

internal class SdkMessages(val paths: Map<String, SourceInput>) : MessageCollector {
    var firstError: Diagnostic? = null
    override fun hasErrors() = firstError != null
    override fun clear() { firstError = null }
    override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
        if (!severity.isError || firstError != null) return
        val span = location?.let {
            val source = paths[it.path] ?: return@let null
            if (it.line < 1 || it.column < 1) return@let null
            val pos = Position(it.line, it.column)
            SourceSpan(source.path, pos, pos, source.module)
        }
        firstError = Diagnostic(Stage.STDLIB, message, span)
    }
}

internal inline fun <T> inScratch(block: (File) -> T): T {
    val scratch = Files.createTempDirectory("kzig-core-").toFile()
    return try { block(scratch) } finally { scratch.deleteRecursively() }
}

internal fun invalidSdk(message: String): Nothing = throw CompilationError(Diagnostic(Stage.STDLIB, message))

/** Same builder for Gradle's bootstrap and the standalone stdlib command. */
fun main(args: Array<String>) {
    require(args.size == 2)
    val sdk = StdlibCompiler.build(Path.of(args[0]))
    sdk.write(Path.of(args[1]))
    println(sdk.summary)
}
