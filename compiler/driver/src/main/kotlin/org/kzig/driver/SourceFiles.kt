package org.kzig.driver

import org.kzig.core.GeneratedFile
import org.kzig.core.SourceInput
import kotlin.io.path.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*

/** Prepare every file before the first rename. Restore earlier replacements on I/O failure. */
fun publish(parent: Path, outputs: List<GeneratedFile>) = publishArtifacts(parent, outputs, emptyMap())

/** Native files are staged alongside headers and indexes without decoding binary bytes. */
fun publishArtifacts(parent: Path, outputs: List<GeneratedFile>, binaries: Map<String, Path>) {
    Files.createDirectories(parent)
    val temporary = mutableListOf<Path>()
    val staged = linkedMapOf<Path, Path>()
    val backups = mutableMapOf<Path, Path>()
    val replaced = mutableListOf<Path>()
    fun temp(): Path = Files.createTempFile(parent, ".kzig-", ".tmp").also(temporary::add)
    try {
        fun stage(name: String, write: (Path) -> Unit) {
            val target = parent.resolve(name)
            if (target.parent != parent || target in staged) throw IOException("invalid output '$target'")
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(target, NOFOLLOW_LINKS)) throw IOException("not a regular file: $target")
                if (outputs.size + binaries.size > 1) backups[target] = Files.copy(target, temp(), REPLACE_EXISTING, COPY_ATTRIBUTES)
            }
            staged[target] = temp().also(write)
        }
        for (output in outputs) stage(output.name) { Files.writeString(it, output.content) }
        for ((name, file) in binaries) stage(name) {
            Files.copy(file, it, REPLACE_EXISTING, COPY_ATTRIBUTES)
        }
        for ((target, file) in staged) {
            Files.move(file, target, REPLACE_EXISTING, ATOMIC_MOVE)
            replaced.add(target)
        }
    } catch (failure: IOException) {
        for (target in replaced.asReversed()) {
            val backup = backups[target]
            try {
                if (backup == null) Files.deleteIfExists(target)
                else Files.move(backup, target, REPLACE_EXISTING, ATOMIC_MOVE)
            } catch (rollback: IOException) {
                // Preserve the backup for manual recovery if the filesystem itself fails.
                temporary.remove(backup)
                failure.addSuppressed(rollback)
            }
        }
        throw failure
    } finally {
        temporary.forEach { Files.deleteIfExists(it) }
    }
}

/** Only a standard IDE index directory establishes a portable project root.
 * Sources outside that root keep their module-local identifiers. */
fun indexRelative(path: Path, indexDirectory: Path?): String? {
    val output = indexDirectory?.toAbsolutePath()?.normalize() ?: return null
    if (!output.endsWith("build/generated/kzig")) return null
    val base = output.parent.parent.parent
    if (base.parent == null) return null
    val file = path.toAbsolutePath().normalize()
    if (!file.startsWith(base)) return null
    return file.relativeTo(base).invariantSeparatorsPathString.takeUnless { name ->
        name.any { it == '\\' || it == ':' || it.isISOControl() }
    }
}

private val generatedImport = Regex("kzig_import_[a-f0-9]{64}\\.zig")

fun readSources(
    roots: List<Path>, module: String, indexDirectory: Path? = null, output: Path? = null,
): List<SourceInput> {
    val files = roots.flatMap { root ->
        when {
            root.isDirectory() -> Files.walk(root).use { paths ->
                paths.filter { file ->
                    (file.extension == "kt" || file.extension == "zig" && !generatedImport.matches(file.name)) &&
                        file.isRegularFile()
                }.map { it to it.relativeTo(root).invariantSeparatorsPathString }.toList()
            }
            root.isRegularFile() -> listOf(root to root.name)
            else -> throw IOException("cannot read source file '$root'")
        }
    }
    if (files.isEmpty()) throw IOException("no Kotlin or Zig sources for module '$module' in $roots")
    if (output != null && output.extension == "zig" && output.exists() &&
        files.any { (path, _) -> path.extension == "zig" && Files.isSameFile(path, output) }) {
        throw IOException("output would replace a Zig source '$output', choose a separate output directory")
    }
    val counts = files.groupingBy { it.second }.eachCount()
    return files.map { (path, relative) ->
        val name = if (counts.getValue(relative) > 1) {
            val absolute = path.toAbsolutePath().normalize()
            val common = files.filter { it.second == relative }.map { it.first.toAbsolutePath().normalize() }
            var base = absolute.parent
            while (base != null && common.any { !it.startsWith(base) }) base = base.parent
            if (base == null) throw IOException("cannot disambiguate source '$path'")
            absolute.relativeTo(base).invariantSeparatorsPathString
        } else relative
        SourceInput(if (module == "main") name else "$module/$name", Files.readString(path), module,
            indexRelative(path, indexDirectory)?.takeIf { it.endsWith(".kt") })
    }.sortedBy { it.path }
}
