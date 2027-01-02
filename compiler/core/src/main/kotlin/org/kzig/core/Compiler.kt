package org.kzig.core

/** Native switches which can affect @import("builtin") during type reflection. */
data class ZigComptimeOptions(
    val optimization: String = "Debug", val cpu: String? = null, val libc: Boolean = false, val pic: Boolean = false,
    val output: ZigOutput = ZigOutput.OBJECT,
)

enum class ZigOutput(val command: String) {
    OBJECT("build-obj"), LIBRARY("build-lib"), EXECUTABLE("build-exe"),
}

data class CompilerOptions(
    val dumpFir: Boolean = false,
    val dumpIr: Boolean = false,
    val outputName: String = "main.zig",
    val emitHeader: Boolean = false,
    val cacheDirectory: String? = null,
    val defaultCStruct: Boolean = false,
    val dumpLayout: Boolean = false,
    val dumpAnalysis: Boolean = false,
    val dumpCapabilities: Boolean = false,
    val emitIndex: Boolean = false,
    val profile: Profile = Profile(),
    val dumpSdk: Boolean = false,
    /** Explicit override for a trusted, locally built Core library. */
    val coreLibrary: String? = null,
    /** Observational only. Disabling it must never change code generation or diagnostics. */
    val trackGenericDependencies: Boolean = true,
    val profileGenerics: Boolean = false,
    val analyzeRegions: Boolean = false,
    val profileRegions: Boolean = false,
    val partialSpecialization: Boolean = false,
    val zigBackend: ZigBackend = ZigBackend.SOURCE,
    /** Public native entry points for a Zig consumer of emitted source. */
    val zigExports: Set<String> = emptySet(),
    /** Concrete Zig argument tuples for a standalone library. */
    val zigSpecializations: Map<String, List<List<String>>> = emptyMap(),
    val zigComptime: ZigComptimeOptions = ZigComptimeOptions(),
) {
    /** Retain the historical default name for callers which only select the backend. */
    val outputStem: String get() = outputName.substringBeforeLast('.')
}

enum class ZigBackend { SOURCE, AST, DIRECT }

enum class Sdk {
    NONE, CORE, STD;

    companion object {
        fun parse(name: String) = requireNotNull(entries.firstOrNull { it.name.equals(name, ignoreCase = true) }) {
            "unknown SDK '$name', expected none, core or std"
        }
    }
}

/** Reserved logical module, not a path or a user-controlled project name. */
const val STDLIB_MODULE = "<stdlib>"

data class SdkBinding(val signature: String, val origin: String, val location: SourceSpan)

/** Target-side services are independently selectable. This configuration is
 * separate from the JDK and libraries used by the host compiler. */
data class Profile(
    /** Legacy shorthand. Leave unset when configuring individual axes. */
    val target: String? = null,
    val stdlib: Boolean = true,
    val gc: Boolean = true,
    val runtime: Boolean = true,
    val exceptions: Boolean = true,
    val threads: Boolean = true,
    val gcStress: Boolean = false,
    val optimizeTemporaries: Boolean = false,
    val experimentalTasks: Boolean = false,
    val stackTraces: Boolean = false,
    val targetArch: String? = null,
    val targetOS: String? = null,
    val targetLib: String? = null,
    /** Unset keeps the original compiler's intrinsic-only resolution. */
    val sdk: Sdk? = null,
) {
    val usesCore: Boolean get() = sdk == Sdk.CORE || sdk == Sdk.STD
    val sdkName: String get() = sdk?.name?.lowercase() ?: if (stdlib) "legacy" else "none"
    val resolvedTarget: CompilationTarget by lazy {
        CompilationTarget.resolve(target, targetArch, targetOS, targetLib)
    }
}

data class CompilationRequest(
    val sources: List<SourceInput>,
    val options: CompilerOptions = CompilerOptions(),
    /** Direct source dependencies per module. Cycles are rejected before invoking K2. */
    val dependencies: Map<String, Set<String>> = emptyMap(),
)

enum class Severity { ERROR, WARNING, INFO }
enum class Stage { INPUT, K2, FIR, IR, CODEGEN, DRIVER, IO, STDLIB }

data class Diagnostic(
    val stage: Stage,
    val message: String,
    val location: SourceSpan? = null,
    val severity: Severity = Severity.ERROR,
    val related: List<SourceSpan> = emptyList(),
) {
    fun render(): String = buildString {
        location?.let { append("$it: ") }
        append("${severity.name.lowercase()}: [$stage] $message")
        related.forEach { append("\n  related: $it") }
    }
}

/** A controlled user error, distinct from an unexpected compiler failure. */
class CompilationError(val diagnostic: Diagnostic) : RuntimeException(diagnostic.message)

data class SourceMapping(val generatedLine: Int, val original: SourceSpan)
data class GeneratedFile(
    val name: String,
    val content: String,
    val mappings: List<SourceMapping> = emptyList(),
)

data class CompilationResult(
    val diagnostics: List<Diagnostic>,
    val outputs: List<GeneratedFile> = emptyList(),
    val dumps: Map<String, String> = emptyMap(),
    val cacheEvents: List<String> = emptyList(),
) {
    val success: Boolean get() = diagnostics.none { it.severity == Severity.ERROR } && outputs.isNotEmpty()
}

fun interface KZigCompiler {
    fun compile(request: CompilationRequest): CompilationResult
}

/** The historical probe supplies sample.CExport itself. */
val C_EXPORTS = setOf("kzig.CExport", "sample.CExport")
