@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.frontend.cache

import org.jetbrains.kotlin.backend.common.phaser.then
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JSCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.*
import org.jetbrains.kotlin.cli.js.K2JSCompiler
import org.jetbrains.kotlin.cli.pipeline.*
import org.jetbrains.kotlin.cli.pipeline.web.*
import org.kzig.frontend.fir.RegisterSemantics
import org.jetbrains.kotlin.cli.pipeline.web.js.JsIrLoadingPipelinePhase
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.kzig.core.SourceInput
import org.kzig.core.CompilationError
import java.io.File

/**
 * K2 2.5's KLIB serializer and loader. We stop before any JS lowering. This
 * adapter has a different built-in library from the authoritative JVM route.
 * Its output is accepted only after a whole-program comparison.
 */
internal class KlibAdapter(private val scratch: File) {
    internal val stdlib = scratch.resolve("kotlin.klib").also { file ->
        requireNotNull(javaClass.getResourceAsStream("/kzig/kotlin.klib")).use { input ->
            file.outputStream().use(input::copyTo)
        }
    }

    private fun libraries(artifacts: List<File>) =
        (listOf(stdlib) + artifacts).joinToString(File.pathSeparator) { it.absolutePath }

    fun serialize(
        name: String,
        sources: Map<String, SourceInput>,
        dependencies: List<File>,
    ): File {
        val sourceRoot = scratch.resolve("src")
        val output = scratch.resolve("out")
        val args = K2JSCompilerArguments().apply {
            moduleName = name
            // A serializer companion supplies the intrinsic absent from the
            // web stdlib. User modules retain the upstream package check.
            allowKotlinPackage = name == "kzig_builtins" && sources.values.all { it.module == "<builtins>" }
            outputDir = output.absolutePath
            libraries = libraries(dependencies)
            relativePathBases = arrayOf(sourceRoot.absolutePath)
            irInlinerBeforeKlibSerialization = "disabled"
            freeArgs = sources.map { (relative, input) ->
                val path = sourceRoot.resolve(relative)
                path.parentFile.mkdirs()
                path.writeText(input.text)
                path.absolutePath
            }
        }
        val messages = CacheMessages()
        val code = Serialize().execute(args, Services.EMPTY, messages)
        check(code == ExitCode.OK && !messages.hasErrors()) { "KLIB serializer rejected $name: ${messages.error}" }
        return output.resolve("$name.klib")
    }

    fun <T : Any> read(main: File, dependencies: List<File>, consume: (List<IrFile>) -> T): T {
        val args = K2JSCompilerArguments().apply {
            irProduceJs = true
            moduleName = "kzig_link"
            outputDir = scratch.resolve("link").absolutePath
            libraries = libraries(dependencies)
            includes = main.absolutePath
        }
        var result: T? = null
        var diagnostic: CompilationError? = null
        val messages = CacheMessages()
        val load = Load { files ->
            try {
                result = consume(files)
            } catch (failure: CompilationError) {
                // Preserve the kZig source span instead of letting the web
                // pipeline translate it into a compiler exception string.
                diagnostic = failure
            }
        }
        val code = load.execute(args, Services.EMPTY, messages)
        diagnostic?.let { throw it }
        check(code == ExitCode.OK && !messages.hasErrors()) { "KLIB loader failed: ${messages.error}" }
        return checkNotNull(result) { "KLIB loader did not produce IR" }
    }

    private class Serialize : AbstractCliPipeline<K2JSCompilerArguments>() {
        override val defaultPerformanceManager = K2JSCompiler().defaultPerformanceManager
        override fun createCompoundPhase(arguments: K2JSCompilerArguments) =
            JsConfigurationPhase then RegisterSemantics(mutableSetOf()) then WebFrontendPipelinePhase then
                WebFir2IrPipelinePhase then NormalizeRefAccess then WebKlibInliningPipelinePhase then WebKlibSerializationPipelinePhase
    }

    private class Load(private val consume: (List<IrFile>) -> Unit) : AbstractCliPipeline<K2JSCompilerArguments>() {
        override val defaultPerformanceManager = K2JSCompiler().defaultPerformanceManager
        override fun createCompoundPhase(arguments: K2JSCompilerArguments) =
            JsConfigurationPhase then JsIrLoadingPipelinePhase then ReadModules(consume)
    }

    private class ReadModules(
        private val consume: (List<IrFile>) -> Unit,
    ) : PipelinePhase<WebLoadedIrPipelineArtifact, WebLoadedIrPipelineArtifact>("ReadKZigKlib") {
        override fun executePhase(input: WebLoadedIrPipelineArtifact): WebLoadedIrPipelineArtifact {
            val modules = input.moduleInfo.dependencies.allDependencies + input.moduleInfo.module
            val userFiles = modules.distinct().filter { it.name.asString() != "<kotlin>" }.flatMap { it.files }
            consume(userFiles)
            return input
        }
    }
}

private class CacheMessages : MessageCollector {
    var error: String? = null
    override fun clear() { error = null }
    override fun hasErrors() = error != null
    override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
        if (severity.isError && error == null) error = message.lineSequence().first().take(240)
    }
}
