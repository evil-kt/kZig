package org.kzig.driver

import org.kzig.core.*
import org.kzig.frontend.coreZigHeaders
import org.kzig.frontend.cache.LocalKlibCache
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.kzig.frontend.K2Frontend
import org.kzig.frontend.ZigSources
import org.kzig.frontend.stdlib.CoreLibrary
import org.kzig.frontend.stdlib.LinkedCore
import org.kzig.frontend.stdlib.StdlibCompiler
import org.kzig.frontend.stdlib.withLinkedCore
import java.nio.file.Path
import org.kzig.lowering.Lowering
import org.kzig.analysis.analyze
import org.kzig.ir.describeLayouts
import org.kzig.analysis.zigImports
import org.kzig.analysis.kotlinTupleCalls
import org.kzig.analysis.describeAnalysis
import org.kzig.zig.ZigEmitter
import org.kzig.zig.ZigAstEmitter
import org.kzig.zig.CHeader

/** Runtime composition lives in the backend. Only the native shell asks for a module on disk. */
fun prepareRuntime(tree: Path, cache: Path): Path? {
    val header = java.nio.file.Files.newBufferedReader(tree).use { it.readLine() }
    if (header == null || !header.startsWith("kzig-ast-v3 "))
        throw java.io.IOException("UnsupportedVersion: expected a kzig-ast-v3 application tree")
    return org.kzig.zig.runtimeModule(header.substringAfter(' '), cache)
}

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
        var specializationDiagnostics = emptyList<Diagnostic>()
        try {
            val target = request.options.profile.resolvedTarget
            validate(request)
            val zig = ZigSources(request.sources, target, request.options.zigComptime)
            val frontendRequest = request.copy(sources = zig.sources, options = request.options.copy(
                zigExports = request.options.zigExports + zig.kotlinPackages))
            val profile = request.options.profile
            val sdk = if (profile.usesCore) CoreLibrary.load(request.options.coreLibrary) else null
            val sdkApi = sdk?.additionalApi.orEmpty()
            var valueClasses = emptySet<String>()
            var verifyingCache = false
            fun generateProgram(files: List<IrFile>, sources: Map<String, SourceInput>, values: Set<String>, core: LinkedCore?): List<GeneratedFile> {
                val dependencyProfile = if (!verifyingCache && request.options.profileGenerics) org.kzig.ir.DependencyProfile() else null
                val regionProfile = if (!verifyingCache && request.options.profileRegions) org.kzig.ir.DependencyProfile() else null
                val planner = org.kzig.analysis.FunctionPlanner(request.options.defaultCStruct)
                val model = Lowering(
                    sources + core?.sources.orEmpty(), request.dependencies, values, core?.bridges.orEmpty(), profile.sdk,
                    request.options.trackGenericDependencies, dependencyProfile,
                    request.options.analyzeRegions || (request.options.profileRegions && !request.options.partialSpecialization),
                    regionProfile, request.options.partialSpecialization, zig.headers + coreZigHeaders, frontendRequest.options.zigExports,
                    request.options.zigSpecializations, zig.kotlinCalls,
                ).lower(files + core?.files.orEmpty(), planner::plan)
                val program = analyze(model, request.options, planner)
                if (dependencyProfile != null) dumps["generic-profile"] = dependencyProfile.describe()
                if (regionProfile != null) dumps["region-profile"] = regionProfile.describe("region")
                if (!verifyingCache) specializationDiagnostics = program.specializationDiagnostics
                if (!verifyingCache && request.options.dumpSdk) dumps["sdk"] = buildString {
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
                if (!verifyingCache && request.options.dumpCapabilities) {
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
                if (!verifyingCache && request.options.dumpAnalysis) dumps["analysis"] = program.describeAnalysis()
                if (!verifyingCache && request.options.dumpLayout) dumps["layout"] = program.describeLayouts()
                if (program.functions.isEmpty() && program.records.isEmpty()) {
                    throw CompilationError(Diagnostic(Stage.IR, "no supported top-level functions"))
                }
                return buildList {
                    when (request.options.zigBackend) {
                        ZigBackend.SOURCE -> add(ZigEmitter().emit(program, request.options.outputName))
                        ZigBackend.AST -> addAll(ZigAstEmitter().emit(program, request.options.outputName))
                        ZigBackend.DIRECT -> add(ZigAstEmitter().direct(program, request.options.outputStem + ".kza"))
                    }
                    for (module in zig.companions(program.zigImports(), program.kotlinTupleCalls())) {
                        if (module.name == request.options.outputName)
                            throw CompilationError(Diagnostic(Stage.INPUT, "output conflicts with Zig import '${module.name}'"))
                        add(module)
                    }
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
            val cache = request.options.cacheDirectory?.let { LocalKlibCache(frontendRequest, events, sdkFingerprint = sdk?.fingerprint, sdkApi = sdkApi) }
            val hit = cache?.read(::generate)
            if (hit != null) {
                outputs += hit
            } else {
                K2Frontend().analyze(frontendRequest, diagnostics, dumps, sdkApi, zig.headers.keys) { module, sources, values ->
                    valueClasses = values
                    if (request.options.dumpFir && values.isNotEmpty()) dumps["values"] = values.sorted().joinToString()
                    outputs += generate(module.files, sources, values)
                }
                if (diagnostics.isEmpty() && outputs.isNotEmpty()) {
                    // Validation may reject a partial KLIB graph. Its dumps
                    // must not replace the source program's published analysis.
                    verifyingCache = true
                    cache?.store(outputs, valueClasses, ::generate)
                }
                else if (cache != null) events += "bypass: source diagnostics"
            }
        } catch (e: CompilationError) {
            diagnostics += e.diagnostic
        } catch (e: Exception) {
            diagnostics += Diagnostic(Stage.DRIVER, "compiler failure: ${e.javaClass.simpleName}: ${e.message}")
        }
        diagnostics += specializationDiagnostics
        if (diagnostics.any { it.severity == Severity.ERROR }) {
            outputs.clear()
        } else if (outputs.isEmpty()) {
            diagnostics += Diagnostic(Stage.DRIVER, "K2 did not produce IR")
        }
        return CompilationResult(diagnostics, outputs, dumps, events)
    }

    private fun validate(request: CompilationRequest) {
        fun invalid(reason: String): Nothing = throw CompilationError(Diagnostic(Stage.INPUT, reason))
        if (request.sources.none { it.name.endsWith(".kt") }) invalid("no Kotlin sources")
        if ((request.options.analyzeRegions || request.options.profileRegions || request.options.partialSpecialization) &&
            !request.options.trackGenericDependencies)
            invalid("region analysis requires generic tracking")
        if (!request.options.profile.stdlib && request.options.profile.usesCore) invalid("--nostd conflicts with the selected SDK")
        if (request.options.coreLibrary != null && !request.options.profile.usesCore) invalid("--core-klib requires --sdk=core or --sdk=std")
        if (request.sources.distinctBy { it.module to it.path }.size != request.sources.size) invalid("duplicate source path")
        for (source in request.sources) {
            if (source.name.substringAfterLast('.', "") !in setOf("kt", "zig") ||
                source.name.substringBeforeLast('.').isEmpty() || source.path.any { it.isISOControl() }) {
                invalid("expected a .kt or .zig source file: ${source.path}")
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
        val extension = if (request.options.zigBackend == ZigBackend.DIRECT && name != "main.zig") ".kza" else ".zig"
        if (!name.endsWith(extension) || name.length == extension.length || '/' in name || '\\' in name || name.any { it.isISOControl() }) {
            invalid("expected a $extension output file name")
        }
    }
}
