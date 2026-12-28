package org.kzig.frontend.stdlib

import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.kzig.core.*
import org.kzig.frontend.cache.KlibAdapter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal const val CORE_MODULE = "kzig_core"
internal const val CORE_PREFIX = "kzig.stdlib."
private const val META = "default/resources/kzig/"
private const val SOURCE = META + "src/"
private const val FORMAT = "kzig-core-v1"
private const val LIMIT = 64 * 1024 * 1024

/** A local IR cache paired with logical source paths for reporting. Never
 * install it as a JVM/JS library or expose its private symbols to applications. */
class CoreLibrary private constructor(
    private val bytes: ByteArray,
    internal val inputs: Map<String, SourceInput>,
    val functions: Int,
    val catalog: String,
) {
    val fingerprint = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    val primitives = catalog.lineSequence().count { "\tprimitive\t" in it }
    val classes = catalog.lineSequence().count { "\tcompiler-class\t" in it }
    val summary get() = "sdk=core kotlin=${KotlinCompilerVersion.VERSION} files=${inputs.size} " +
        "functions=$functions classes=$classes primitives=$primitives sha256=$fingerprint"

    private val publicSignatures by lazy {
        catalog.lineSequence().filter { "\tpublic\t" in it && "\tcompiler-class\t" !in it }
            .map { it.substringAfterLast('\t') }.toSet()
    }

    val additionalApi: List<SourceInput> by lazy {
        if (fingerprint == bundled.fingerprint) emptyList() else {
            val extra = publicSignatures - bundled.publicSignatures
            if (extra.isEmpty()) emptyList() else withIr { CoreLinker(it, inputs).headers(extra) }
        }
    }

    fun write(output: Path) {
        val path = output.toAbsolutePath()
        if (!path.fileName.toString().endsWith(".klib")) invalidSdk("Core output must end in .klib")
        if (Files.exists(path, NOFOLLOW_LINKS) && !Files.isRegularFile(path, NOFOLLOW_LINKS))
            invalidSdk("invalid Core output path '$path'")
        Files.createDirectories(path.parent)
        val temp = Files.createTempFile(path.parent, ".core-", ".klib")
        try {
            Files.write(temp, bytes)
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
    }

    internal fun <T : Any> withIr(consume: (List<IrFile>) -> T): T = inScratch { scratch ->
        val file = scratch.resolve("core.klib").apply { writeBytes(bytes) }
        try {
            KlibAdapter(scratch).read(file, emptyList(), consume)
        } catch (e: CompilationError) {
            throw e
        } catch (e: IllegalStateException) {
            invalidSdk("Core KLIB read failed: ${e.message}")
        }
    }

    companion object {
        private val bundled by lazy {
            val data = CoreLibrary::class.java.getResourceAsStream("/kzig/sdk/core.klib")?.use { it.readBytes() }
                ?: invalidSdk("bundled Core KLIB missing from compiler distribution")
            decode(data)
        }

        fun load(file: String? = null): CoreLibrary {
            if (file == null) return bundled
            val path = Path.of(file)
            if (!Files.isRegularFile(path) || Files.size(path) > LIMIT) invalidSdk("cannot read Core KLIB '$file'")
            return decode(Files.readAllBytes(path))
        }

        private fun entries(bytes: ByteArray): Map<String, ByteArray> {
            val entries = sortedMapOf<String, ByteArray>()
            var remaining = LIMIT
            ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val item = zip.nextEntry ?: break
                    if (item.isDirectory) continue
                    if (item.name.split('/').any { it == "." || it == ".." || it.isEmpty() } ||
                        item.name.any { it == '\\' || it.isISOControl() } || item.name in entries)
                        invalidSdk("invalid entry in Core KLIB")
                    val content = zip.readNBytes(remaining + 1)
                    remaining -= content.size
                    if (remaining < 0) invalidSdk("Core KLIB exceeds uncompressed size limit")
                    entries[item.name] = content
                }
            }
            return entries
        }

        private fun digest(files: Map<String, ByteArray>): String {
            val md = MessageDigest.getInstance("SHA-256")
            for ((name, bytes) in files.toSortedMap()) {
                if (name == META + "manifest") continue
                md.update(name.encodeToByteArray())
                md.update(0.toByte())
                md.update(bytes.size.toString().encodeToByteArray())
                md.update(0.toByte())
                md.update(bytes)
            }
            return md.digest().toHexString()
        }

        internal fun pack(inputs: Map<String, SourceInput>, klib: File, count: Int, catalog: String): CoreLibrary {
            val files = entries(klib.readBytes()).toSortedMap()
            files[META + "catalog.tsv"] = catalog.toByteArray()
            if (inputs.values.any { it.text.startsWith("// kZig extracts selected declarations from Kotlin") }) {
                for (notice in listOf("LICENSE.txt", "NOTICE.txt", "COPYRIGHT.txt")) {
                    val data = CoreLibrary::class.java.getResourceAsStream("/kzig/bootstrap/kotlin/$notice")
                        ?.use { it.readBytes() } ?: invalidSdk("missing Kotlin notice $notice")
                    files[META + "kotlin/$notice"] = data
                }
            }
            for ((name, source) in inputs) files[SOURCE + name] = source.text.toByteArray()
            files[META + "manifest"] = "$FORMAT\n${KotlinCompilerVersion.VERSION}\n$count\n${digest(files)}\n".toByteArray()
            val data = ByteArrayOutputStream()
            ZipOutputStream(data).use { zip ->
                for ((name, content) in files) {
                    zip.putNextEntry(ZipEntry(name).apply { setTimeLocal(LocalDateTime.of(1980, 2, 1, 0, 0)) })
                    zip.write(content)
                    zip.closeEntry()
                }
            }
            return decode(data.toByteArray())
        }

        private fun decode(bytes: ByteArray): CoreLibrary {
            val files = try { entries(bytes) } catch (e: java.io.IOException) {
                invalidSdk("damaged Core KLIB: ${e.message}")
            }
            val version = files[META + "manifest"]?.decodeToString()?.lines()
            if (version?.getOrNull(0) != FORMAT || version.getOrNull(1) != KotlinCompilerVersion.VERSION)
                invalidSdk("expected a kZig Core KLIB for Kotlin ${KotlinCompilerVersion.VERSION}")
            val count = version.getOrNull(2)?.toIntOrNull() ?: invalidSdk("missing SDK function count")
            if (version.getOrNull(3) != digest(files)) invalidSdk("Core KLIB contents do not match the manifest")
            val catalog = files[META + "catalog.tsv"]?.decodeToString() ?: invalidSdk("missing Core catalog")
            val src = files.filterKeys { it.startsWith(SOURCE) && it.endsWith(".kt") }
                .map { (name, data) ->
                    val path = name.removePrefix(SOURCE)
                    path to SourceInput(path, data.decodeToString(), STDLIB_MODULE)
                }.toMap()
            if (count <= 0 || src.isEmpty()) invalidSdk("empty Core KLIB")
            return CoreLibrary(bytes, src, count, catalog)
        }
    }
}
