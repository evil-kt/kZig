@file:OptIn(org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class)

package org.kzig.frontend

import org.jetbrains.kotlin.backend.common.phaser.then
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.*
import org.jetbrains.kotlin.cli.pipeline.*
import org.jetbrains.kotlin.cli.pipeline.jvm.*
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.renderer.FirRenderer
import org.jetbrains.kotlin.fir.types.*
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.util.dump
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.util.PerformanceManagerImpl
import org.kzig.core.*
import org.kzig.frontend.fir.RegisterSemantics
import org.kzig.frontend.stdlib.apiClasspath
import org.kzig.frontend.fir.checkConstants
import java.io.File
import java.nio.file.Files

/** All references to the compiler's session stay inside [consume]. */
class K2Frontend {
    internal val builtins = SourceInput(
        "kzig/Builtins.kt",
        requireNotNull(javaClass.getResource("/kzig/Builtins.kt")).readText(),
        "<builtins>",
    )

    internal fun intrinsics(tasks: Boolean): List<SourceInput> = buildList {
        add(builtins)
        if (tasks) add(SourceInput("kzig/Tasks.kt",
            requireNotNull(javaClass.getResource("/kzig/Tasks.kt")).readText(), builtins.module))
    }

    fun analyze(
        request: CompilationRequest,
        diagnostics: MutableList<Diagnostic>,
        dumps: MutableMap<String, String>,
        sdkApi: List<SourceInput> = emptyList(),
        zigHeaders: Set<SourceInput> = emptySet(),
        consume: (IrModuleFragment, Map<String, SourceInput>, Set<String>) -> Unit,
    ) {
        val directory = Files.createTempDirectory("kzig-src-").toFile()
        try {
            val intrinsicFiles = intrinsics(request.options.profile.experimentalTasks)
            val inputs = (request.sources + intrinsicFiles)
                .sortedWith(compareBy(SourceInput::module, SourceInput::path))
                .mapIndexed { index, source ->
                    val path = File(directory, index.toString()).resolve(source.name)
                    path.parentFile.mkdirs()
                    path.writeText(source.text)
                    path.absolutePath to source
                }.toMap()
            val messages = Messages(inputs, diagnostics)
            val args = K2JVMCompilerArguments().apply {
                fullValueClasses = true
                // The fast reader invokes a deprecated Unsafe cleaner on JDK 25.
                // Use the standard JAR reader there without suppressing JVM warnings.
                if (Runtime.version().feature() >= 25) useFastJarFileSystem = false
                noStdlib = true
                noReflect = true
                val host = File(Unit::class.java.protectionDomain.codeSource.location.toURI()).absolutePath
                classpath = apiClasspath(sdkApi, directory, host)
                freeArgs = inputs.keys.toList()
                moduleName = "kzig"
            }
            val values = mutableSetOf<String>()
            val pipeline = Pipeline(
                RegisterSemantics(values),
                CheckFir(inputs, diagnostics, dumps, request.options, request.dependencies, zigHeaders),
                Handover(inputs, dumps, request.options) { module, files -> consume(module, files, values) },
            )
            val code = pipeline.execute(args, Services.EMPTY, messages)
            pipeline.handover.failure?.let { throw it }
            if (code != ExitCode.OK && !messages.hasErrors()) {
                diagnostics += Diagnostic(Stage.K2, "K2 ended with $code")
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}

private class Messages(
    private val inputs: Map<String, SourceInput>,
    private val out: MutableList<Diagnostic>,
) : MessageCollector {
    override fun clear() = Unit
    override fun hasErrors() = out.any { it.severity == Severity.ERROR }

    override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
        val level = when {
            severity.isError -> Severity.ERROR
            severity.isWarning -> Severity.WARNING
            else -> return
        }
        val span = location?.let { loc ->
            val input = inputs[loc.path] ?: return@let null
            if (loc.line < 1 || loc.column < 1) return@let null
            val start = Position(loc.line, loc.column)
            val end = if (loc.lineEnd > 0 && loc.columnEnd > 0) Position(loc.lineEnd, loc.columnEnd) else start
            SourceSpan(input.path, start, end, input.module)
        }
        out += Diagnostic(Stage.K2, message, span, level)
    }
}

private class Pipeline(
    private val semantics: RegisterSemantics,
    private val check: CheckFir,
    val handover: Handover,
) : AbstractCliPipeline<K2JVMCompilerArguments>() {
    override val defaultPerformanceManager = PerformanceManagerImpl(JvmPlatforms.defaultJvmPlatform, "kZig")

    override fun createCompoundPhase(arguments: K2JVMCompilerArguments) =
        JvmConfigurationPipelinePhase then semantics then JvmFrontendPipelinePhase then check then
            JvmFir2IrPipelinePhase then handover
}

private val cPrimitives = setOf("Int", "Long", "Byte", "Short", "UInt", "ULong", "UByte", "UShort",
    "Char", "Boolean", "Float", "Double")
    .map { "kotlin.$it" }.toSet()

private class CheckFir(
    private val inputs: Map<String, SourceInput>,
    private val diagnostics: MutableList<Diagnostic>,
    private val dumps: MutableMap<String, String>,
    private val options: CompilerOptions,
    private val dependencies: Map<String, Set<String>>,
    private val zigHeaders: Set<SourceInput>,
) : PipelinePhase<JvmFrontendPipelineArtifact, JvmFrontendPipelineArtifact>("CheckKZigFir") {
    override fun executePhase(input: JvmFrontendPipelineArtifact): JvmFrontendPipelineArtifact? {
        val files = input.frontendOutput.outputs.flatMap { it.fir }
        checkConstants(files, inputs, dependencies, diagnostics)
        if (options.dumpFir) dumps["fir"] = files.joinToString("\n") { FirRenderer().renderElementAsString(it) }
        for (file in files) {
            val source = inputs.getValue(file.sourceFile!!.path!!)
            for (klass in file.declarations.filterIsInstance<FirRegularClass>()) {
                val annotations = klass.annotations.map { it.annotationTypeRef.coneType.classId?.asSingleFqName()?.asString() }
                if ("kzig.IdentityClass" in annotations && (!klass.status.isData || "kzig.CStruct" in annotations)) {
                    diagnostics += Diagnostic(Stage.FIR, "@IdentityClass requires a data class without @CStruct",
                        klass.source?.let { source.span(it.startOffset, it.endOffset) })
                }
            }
            // Generated Zig headers have a typed native ABI, independent of the C validator.
            if (source in zigHeaders) continue
            for (function in file.declarations.filterIsInstance<FirNamedFunction>()) {
                val exported = function.annotations.any {
                    it.annotationTypeRef.coneType.classId?.asSingleFqName()?.asString() in C_EXPORTS
                }
                if (!exported && !function.status.isExternal) continue
                val signature = function.valueParameters.map { it.returnTypeRef } + function.returnTypeRef
                for (ref in signature) {
                    val type = ref.coneType
                    val fq = type.classId?.asSingleFqName()?.asString()
                    val buffer = function.valueParameters.any { param ->
                        param.returnTypeRef === ref && param.annotations.any {
                            it.annotationTypeRef.coneType.classId?.asSingleFqName()?.asString() == "kzig.CBuffer"
                        }
                    }
                    val primitive = fq in cPrimitives || (ref === function.returnTypeRef && fq == "kotlin.Unit")
                    val record = fq != null && !fq.startsWith("kotlin.") && !fq.startsWith("java.")
                    val pointer = fq == "zig.types.ZigPtr" || ref !== function.returnTypeRef && fq == "kzig.SelfHostMemoryRef"
                    if (type is ConeErrorType || pointer || (!type.isMarkedNullable && (primitive || record || buffer))) continue
                    val at = ref.source ?: function.source
                    diagnostics += Diagnostic(
                        Stage.FIR,
                        "expected non-null C-compatible type in C signature of ${function.name}",
                        at?.let { source.span(it.startOffset, it.endOffset) },
                    )
                }
            }
        }
        return input.takeUnless { diagnostics.any { it.severity == Severity.ERROR } }
    }
}

private class Handover(
    private val inputs: Map<String, SourceInput>,
    private val dumps: MutableMap<String, String>,
    private val options: CompilerOptions,
    private val consume: (IrModuleFragment, Map<String, SourceInput>) -> Unit,
) : PipelinePhase<JvmFir2IrPipelineArtifact, JvmFir2IrPipelineArtifact>("KZigHandover") {
    var failure: CompilationError? = null
    override fun executePhase(input: JvmFir2IrPipelineArtifact): JvmFir2IrPipelineArtifact {
        val module = input.result.irModuleFragment
        if (options.dumpIr) {
            dumps["ir"] = inputs.entries.fold(module.dump()) { dump, (file, source) -> dump.replace(file, source.path) }
        }
        // Keep target diagnostics out of K2's internal exception renderer.
        try {
            consume(module, inputs)
        } catch (error: CompilationError) {
            failure = error
        }
        return input
    }
}
