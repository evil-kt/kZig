package org.kzig.gradle

import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.kzig.core.*
import org.kzig.driver.Compiler
import org.kzig.driver.publish
import org.kzig.driver.readSources
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

interface CompileParameters : WorkParameters {
    val source: DirectoryProperty
    val modules: MapProperty<String, String>
    val output: DirectoryProperty
    val cache: DirectoryProperty
    val baseName: Property<String>
    val sdk: Property<String>
    val coreLibrary: RegularFileProperty
    val targetArch: Property<String>
    val targetOS: Property<String>
    val targetLib: Property<String>
    val emitHeader: Property<Boolean>
    val emitIndex: Property<Boolean>
    val defaultCStruct: Property<Boolean>
    val noGc: Property<Boolean>
    val noRuntime: Property<Boolean>
    val noStd: Property<Boolean>
    val noExceptions: Property<Boolean>
    val singleThreaded: Property<Boolean>
    val stackTraces: Property<Boolean>
    val gcStress: Property<Boolean>
    val optimizeTemporaries: Property<Boolean>
    val experimentalTasks: Property<Boolean>
}

/** All compiler work belongs to the isolated worker, never the Gradle model. */
abstract class CompileAction : WorkAction<CompileParameters> {
    override fun execute() {
        val logger = Logging.getLogger(CompileAction::class.java)
        val p = parameters
        val modules = p.modules.get()
        val directory = p.output.get().asFile.toPath()
        val indexDirectory = directory.takeIf { p.emitIndex.get() }
        val sources = readSources(listOf(p.source.get().asFile.toPath()), "main", indexDirectory) + modules.flatMap { (name, path) ->
            readSources(listOf(Path.of(path)), name, indexDirectory)
        }
        val config = CompilerOptions(
            outputName = p.baseName.get() + ".zig",
            emitHeader = p.emitHeader.get(),
            emitIndex = p.emitIndex.get(),
            defaultCStruct = p.defaultCStruct.get(),
            cacheDirectory = p.cache.orNull?.asFile?.absolutePath,
            coreLibrary = p.coreLibrary.orNull?.asFile?.absolutePath,
            profile = Profile(
                sdk = p.sdk.orNull?.let(Sdk::parse),
                stackTraces = p.stackTraces.get(),
                gcStress = p.gcStress.get(),
                optimizeTemporaries = p.optimizeTemporaries.get(),
                experimentalTasks = p.experimentalTasks.get(),
                targetArch = p.targetArch.get(), targetOS = p.targetOS.get(), targetLib = p.targetLib.get(),
                stdlib = !p.noStd.get(), gc = !p.noGc.get(),
                runtime = !p.noRuntime.get(), exceptions = !p.noExceptions.get(), threads = !p.singleThreaded.get(),
            ),
        )
        val result = Compiler().compile(CompilationRequest(sources, config, mapOf("main" to modules.keys)))
        result.cacheEvents.forEach { logger.info("kZig cache $it") }
        for (item in result.diagnostics) when (item.severity) {
            Severity.ERROR -> logger.error(item.render())
            Severity.WARNING -> logger.warn(item.render())
            Severity.INFO -> logger.info(item.render())
        }
        if (!result.success) throw GradleException("kZig compilation failed")
        publishBuild(directory, result.outputs)
    }

    /** The task owns only its last generated files. Preserve hand-edited files,
     * and do not remove old results until every new artifact has been staged. */
    private fun publishBuild(folder: Path, files: List<GeneratedFile>) {
        val manifest = ".kzig-outputs"
        val previous = folder.resolve(manifest)
        val prior = if (Files.isRegularFile(previous, NOFOLLOW_LINKS) && Files.size(previous) <= 16384) {
            Files.readAllLines(previous)
        } else emptyList()
        fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).toHexString()
        val record = files.joinToString("\n") { "${digest(it.content.toByteArray())}\t${it.name}" }
        publish(folder, files + GeneratedFile(manifest, record))
        for (line in prior) {
            val name = line.substringAfter('\t', "")
            if (!name.endsWith(".zig") && !name.endsWith(".h") && !name.endsWith(".kzig.json")) continue
            if (name.any { it == '/' || it == '\\' || it.isISOControl() } || files.any { it.name == name }) continue
            val old = folder.resolve(name)
            if (old.parent == folder && Files.isRegularFile(old, NOFOLLOW_LINKS) &&
                Files.size(old) <= 64L * 1024 * 1024 && digest(Files.readAllBytes(old)) == line.substringBefore('\t')
            ) Files.deleteIfExists(old)
        }
    }
}
