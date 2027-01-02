package org.kzig.frontend.cache

import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.kzig.core.*
import org.kzig.frontend.K2Frontend
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.security.MessageDigest

/**
 * The cache is disposable. A verified entry contains Kotlin IR, never generated
 * Zig or chosen layouts. The marker binds a linked result to its source oracle.
 */
class LocalKlibCache(
    private val request: CompilationRequest,
    private val events: MutableList<String>,
    private val pipelineVersion: String = "kzig-0.1-k2-7",
    private val sdkFingerprint: String? = null,
    sdkApi: List<SourceInput> = emptyList(),
) {
    private val directory = File(requireNotNull(request.options.cacheDirectory)).absoluteFile
    private val frontend = K2Frontend()
    private val builtins = frontend.builtins
    private val cacheOnly = SourceInput("kzig/KlibSync.kt",
        requireNotNull(javaClass.getResource("/kzig/KlibSync.kt")).readText(), builtins.module)
    private val sources = (request.sources + frontend.intrinsics(request.options.profile.experimentalTasks) + cacheOnly + sdkApi)
        .groupBy { it.module }
    private val units = linkedMapOf<String, UnitEntry>()
    private val root = (sources.keys - builtins.module - request.dependencies.values.flatten().toSet()).singleOrNull()
    private val enabled = root != null && !request.options.dumpIr && !request.options.dumpFir

    private data class UnitEntry(
        val module: String,
        val key: String,
        val inputs: Map<String, SourceInput>,
        val path: File,
        val digest: File,
        val dependencies: List<UnitEntry>,
    ) {
        fun valid(): Boolean = path.isFile && digest.isFile && digest.length() == 64L &&
            digest.readText() == sha256(path.readBytes())
    }

    private fun unit(module: String): UnitEntry {
        units[module]?.let { return it }
        val children = if (module == builtins.module) emptyList() else {
            (request.dependencies[module].orEmpty().sorted() + builtins.module).map(::unit)
        }
        val name = if (module == builtins.module) "kzig_builtins" else "src_$module"
        val files = sources.getValue(module).sortedBy { it.path }
            .mapIndexed { index, source -> "$name/$index/${source.name}" to source }.toMap()
        val key = digest {
            field(KotlinCompilerVersion.VERSION)
            field(pipelineVersion)
            sdkFingerprint?.let { field(it) }
            field(request.options.profile.resolvedTarget.name)
            field(name)
            files.values.forEach { field(it.path); field(it.text) }
            children.forEach { field(it.key) }
        }
        val entry = UnitEntry(
            name, key, files, directory.resolve("$key.klib"), directory.resolve("$key.sha256"), children,
        )
        units[module] = entry
        return entry
    }

    private val entry by lazy { unit(requireNotNull(root)) }
    private val marker by lazy {
        val key = digest {
            field(entry.key)
            field(request.options.emitHeader.toString())
            request.options.zigExports.sorted().forEach { field("zig-export:$it") }
            request.options.zigSpecializations.toSortedMap().forEach { (key, variants) ->
                variants.forEach { field("zig-specialize:$key=${it.joinToString(",")}") }
            }
            field(request.options.emitIndex.toString())
            // Both backends can reuse the same IR. Only the verified output set differs.
            if (request.options.zigBackend != ZigBackend.SOURCE) field(request.options.zigBackend.name)
            // Relocating inputs within a project changes the editor snapshot only.
            // Keep the serialized IR reusable and select a matching output oracle.
            if (request.options.emitIndex) {
                units.values.forEach { unit -> unit.inputs.values.forEach { field(it.projectPath.orEmpty()) } }
            }
            field(request.options.defaultCStruct.toString())
            // The normalized target (including any CPU feature) is in entry.key.
            // Aliases and CLI spelling must not affect the verification marker.
            field(request.options.profile.copy(target = null, targetArch = null, targetOS = null, targetLib = null).toString())
        }
        directory.resolve("$key.verified")
    }

    fun read(compile: (List<IrFile>, Map<String, SourceInput>, Set<String>) -> List<GeneratedFile>): List<GeneratedFile>? {
        if (!enabled) {
            events += "bypass: dumps or multiple root modules"
            return null
        }
        return attempt {
            if (!marker.isFile) {
                events += "miss: no verified program"
                return@attempt null
            }
            val invalid = units.values.firstOrNull { !it.valid() }
            if (invalid != null) {
                events += "miss: missing or corrupt ${invalid.module}"
                return@attempt null
            }
            check(marker.length() in 64L..1_048_576L) { "invalid verification record" }
            val metadata = marker.readLines()
            val values = metadata.drop(1).toSet()
            val outputs = load(values, compile)
            check(metadata.first() == fingerprint(outputs, values)) { "program output changed" }
            events += "hit: ${entry.module} (${units.size} KLIBs)"
            outputs
        }
    }

    fun store(
        baseline: List<GeneratedFile>,
        values: Set<String>,
        compile: (List<IrFile>, Map<String, SourceInput>, Set<String>) -> List<GeneratedFile>,
    ) {
        if (!enabled) return
        attempt {
            Files.createDirectories(directory.toPath())
            entry // Populate in dependency order.
            withAdapter { adapter ->
                for (unit in units.values) {
                    if (unit.valid()) {
                        events += "reuse: ${unit.module}"
                        continue
                    }
                    val dependencies = linkedSetOf<File>()
                    fun include(child: UnitEntry) {
                        if (dependencies.add(child.path)) child.dependencies.forEach(::include)
                    }
                    unit.dependencies.forEach(::include)
                    val artifact = adapter.serialize(unit.module, unit.inputs, dependencies.toList()).readBytes()
                    atomicWrite(unit.path, artifact)
                    atomicWrite(unit.digest, sha256(artifact).toByteArray())
                    events += "built: ${unit.module}"
                }
            }
            val roundTrip = load(values, compile)
            check(baseline == roundTrip) { "KLIB round trip differs from source" }
            val metadata = listOf(fingerprint(baseline, values)) + values.sorted()
            atomicWrite(marker, metadata.joinToString("\n").toByteArray())
            events += "verified: ${entry.module}"
        }
    }

    private fun load(values: Set<String>, compile: (List<IrFile>, Map<String, SourceInput>, Set<String>) -> List<GeneratedFile>) =
        withAdapter { adapter ->
            val inputs = units.values.flatMap { it.inputs.entries }.associate { it.toPair() }
            val dependencies = units.values.filter { it !== entry }.map { it.path }
            adapter.read(entry.path, dependencies) { files ->
                check(files.map { it.fileEntry.name }.toSet() == inputs.keys) { "KLIB source paths changed" }
                compile(files, inputs, values)
            }
        }

    private fun <T> withAdapter(action: (KlibAdapter) -> T): T {
        val scratch = Files.createTempDirectory("kzig-klib-").toFile()
        return try {
            action(KlibAdapter(scratch))
        } finally {
            scratch.deleteRecursively()
        }
    }

    private fun <T> attempt(action: () -> T): T? = try {
        action()
    } catch (e: Exception) {
        val reason = if (e is CompilationError) e.diagnostic.render() else e.message
        events += "fallback: ${reason?.lineSequence()?.firstOrNull()?.take(300) ?: e.javaClass.simpleName}"
        null
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val tmp = Files.createTempFile(directory.toPath(), ".write-", ".tmp")
        try {
            Files.write(tmp, bytes)
            Files.move(tmp, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun fingerprint(outputs: List<GeneratedFile>, values: Set<String>) = digest {
        values.sorted().forEach { field(it) }
        units.values.forEach { field(it.digest.readText()) }
        outputs.forEach { output ->
            field(output.content)
            output.mappings.forEach {
                field(it.generatedLine.toString())
                field(it.original.toString())
                field(it.original.end.toString())
                field(it.original.module)
            }
        }
    }
}

private fun sha256(bytes: ByteArray) = digest { update(bytes) }

private inline fun digest(body: MessageDigest.() -> Unit): String =
    MessageDigest.getInstance("SHA-256").apply(body).digest().toHexString()

private fun MessageDigest.field(value: String) {
    val bytes = value.toByteArray()
    update("${bytes.size}:".toByteArray())
    update(bytes)
}
