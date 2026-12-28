package org.kzig.driver

import org.kzig.core.*
import org.kzig.frontend.cache.LocalKlibCache
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.kzig.frontend.K2Frontend
import org.kzig.frontend.stdlib.CoreLibrary
import org.kzig.frontend.stdlib.LinkedCore
import org.kzig.frontend.stdlib.StdlibCompiler
import org.kzig.frontend.stdlib.withLinkedCore
import java.nio.file.Path
import org.kzig.lowering.Lowering
import org.kzig.analysis.analyze
import org.kzig.ir.describeLayouts
import org.kzig.analysis.describeAnalysis
import org.kzig.zig.ZigEmitter
import org.kzig.zig.CHeader

class Compiler : KZigCompiler {
    /** A separate phase with no application source roots or application options. */
    fun compileStdlib(sourceRoot: Path? = null, output: Path? = null, dumpSdk: Boolean = false): String {
        val library = StdlibCompiler.build(sourceRoot)
        output?.let(library::write)
        return if (dumpSdk) library.summary + "\n" + library.catalog.trimEnd() else library.summary
    }

    override fun compile(request: CompilationRequest): CompilationResult {
        val diagnostics = mutableListOf<Diagnostic>()
        val outputs = mutableListOf<GeneratedFile>()
        val dumps = mutableMapOf<String, String>()
        val events = mutableListOf<String>()
        try {
            val target = request.options.profile.resolvedTarget
            validate(request)
            val profile = request.options.profile
            val sdk = if (profile.usesCore) CoreLibrary.load(request.options.coreLibrary) else null
            val sdkApi = sdk?.additionalApi.orEmpty()
            var valueClasses = emptySet<String>()
            fun generateProgram(files: List<IrFile>, sources: Map<String, SourceInput>, values: Set<String>, core: LinkedCore?): List<GeneratedFile> {
                val model = Lowering(
                    sources + core?.sources.orEmpty(), request.dependencies, values, core?.bridges.orEmpty(), profile.sdk,
                ).lower(files + core?.files.orEmpty())
                val program = analyze(model, request.options)
                if (request.options.dumpSdk) dumps["sdk"] = buildString {
                    appendLine("sdk=${profile.sdkName}")
                    if (sdk != null) {
                        appendLine("core=${sdk.fingerprint}")
                        appendLine("available=${sdk.functions + sdk.classes + sdk.primitives}")
                        appendLine("functions=${sdk.functions}")
                        appendLine("classes=${sdk.classes}")
                        appendLine("primitives=${sdk.primitives}")
                    }
                    val bindings = core?.bindings.orEmpty()
                    appendLine("selected=${bindings.size}")
                    for (item in bindings) appendLine("${item.origin} ${item.signature} @ ${item.location}")
                }.trimEnd()
                if (request.options.dumpCapabilities) {
                    dumps["capabilities"] = buildString {
                        appendLine("target=${target.name}")
                        appendLine("targetArch=${target.targetArch}")
                        appendLine("targetOS=${target.targetOS}")
                        appendLine("targetLib=${target.targetLib}")
                        appendLine("zigTarget=${target.zigTarget}")
                        target.zigCpu?.let { appendLine("zigCpu=$it") }
                        appendLine("sdk=${profile.sdkName}")
                        if (program.capabilities.isEmpty()) append("runtime=none")
                        program.capabilities.forEach { (key, path) -> appendLine("$key: $path") }
                    }.trimEnd()
                }
                if (request.options.dumpAnalysis) dumps["analysis"] = program.describeAnalysis()
                if (request.options.dumpLayout) dumps["layout"] = program.describeLayouts()
                if (program.functions.isEmpty() && program.records.isEmpty()) {
                    throw CompilationError(Diagnostic(Stage.IR, "no supported top-level functions"))
                }
                return buildList {
                    add(ZigEmitter().emit(program, request.options.outputName))
                    if (request.options.emitHeader) add(CHeader().emit(program, request.options.outputName))
                    if (request.options.emitIndex) add(analysisIndex(program, request, core?.bindings.orEmpty(), sdk?.fingerprint))
                }
            }
            fun generate(files: List<IrFile>, sources: Map<String, SourceInput>, values: Set<String>) =
                if (sdk == null) generateProgram(files, sources, values, null)
                else {
                    val app = if (sdkApi.isEmpty()) files else files.filterNot { sources[it.fileEntry.name] in sdkApi }
                    sdk.withLinkedCore(app) { generateProgram(app, sources, values, it) }
                }
            val cache = request.options.cacheDirectory?.let { LocalKlibCache(request, events, sdkFingerprint = sdk?.fingerprint, sdkApi = sdkApi) }
            val hit = cache?.read(::generate)
            if (hit != null) {
                outputs += hit
            } else {
                K2Frontend().analyze(request, diagnostics, dumps, sdkApi) { module, sources, values ->
                    valueClasses = values
                    if (request.options.dumpFir && values.isNotEmpty()) dumps["values"] = values.sorted().joinToString()
                    outputs += generate(module.files, sources, values)
                }
                if (diagnostics.isEmpty() && outputs.isNotEmpty()) cache?.store(outputs, valueClasses, ::generate)
                else if (cache != null) events += "bypass: source diagnostics"
            }
        } catch (e: CompilationError) {
            diagnostics += e.diagnostic
        } catch (e: Exception) {
            diagnostics += Diagnostic(Stage.DRIVER, "compiler failure: ${e.javaClass.simpleName}: ${e.message}")
        }
        if (diagnostics.any { it.severity == Severity.ERROR }) {
            outputs.clear()
        } else if (outputs.isEmpty()) {
            diagnostics += Diagnostic(Stage.DRIVER, "K2 did not produce IR")
        }
        return CompilationResult(diagnostics, outputs, dumps, events)
    }

    private fun validate(request: CompilationRequest) {
        fun invalid(reason: String): Nothing = throw CompilationError(Diagnostic(Stage.INPUT, reason))
        if (request.sources.isEmpty()) invalid("no Kotlin sources")
        if (!request.options.profile.stdlib && request.options.profile.usesCore) invalid("--nostd conflicts with the selected SDK")
        if (request.options.coreLibrary != null && !request.options.profile.usesCore) invalid("--core-klib requires --sdk=core or --sdk=std")
        if (request.sources.distinctBy { it.module to it.path }.size != request.sources.size) invalid("duplicate source path")
        for (source in request.sources) {
            if (!source.name.endsWith(".kt") || source.name.length == 3 || source.path.any { it.isISOControl() }) {
                invalid("expected a .kt source file: ${source.path}")
            }
        }
        if (request.options.profile.gcStress && (!request.options.profile.gc || !request.options.profile.runtime)) {
            invalid("--gc-stress requires --no-gc and --no-runtime to be disabled")
        }
        val modules = request.sources.map { it.module }.toSet()
        if (modules.any { !it.matches(Regex("[A-Za-z_][A-Za-z0-9_.-]*")) }) invalid("invalid module name")
        val visited = mutableSetOf<String>()
        val active = linkedSetOf<String>()
        fun visit(module: String) {
            if (module !in modules) invalid("unknown source module '$module'")
            if (module in visited) return
            if (!active.add(module)) invalid("cyclic source dependency: ${(active.toList() + module).joinToString(" -> ")}")
            request.dependencies[module].orEmpty().forEach(::visit)
            active.remove(module)
            visited.add(module)
        }
        (modules + request.dependencies.keys).forEach(::visit)
        val name = request.options.outputName
        if (!name.endsWith(".zig") || name.length == 4 || '/' in name || '\\' in name || name.any { it.isISOControl() }) {
            invalid("expected a .zig output file name")
        }
    }
}
