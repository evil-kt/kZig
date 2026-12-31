package org.kzig.gradle

import org.gradle.api.*
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.workers.*
import org.kzig.core.CompilationError
import org.kzig.core.CompilationTarget
import org.kzig.driver.indexRelative
import javax.inject.Inject

abstract class SourceModule @Inject constructor(@get:Input val name: String) {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val directory: DirectoryProperty
}

abstract class KZigOptions @Inject constructor(objects: ObjectFactory) {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDirectory: DirectoryProperty
    @get:Nested
    val modules: NamedDomainObjectContainer<SourceModule> = objects.domainObjectContainer(SourceModule::class.java)
    @get:Input abstract val baseName: Property<String>
    @get:Input abstract val emitIndex: Property<Boolean>
    @get:Input abstract val emitHeader: Property<Boolean>
    @get:Optional @get:Input abstract val sdk: Property<String>
    @get:Optional @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val coreLibrary: RegularFileProperty
    // Only the three normalized axes participate in the task fingerprint.
    @get:Internal abstract val target: Property<String>
    @get:Internal abstract val targetArch: Property<String>
    @get:Internal abstract val targetOS: Property<String>
    @get:Internal val targetOs: Property<String> get() = targetOS
    @get:Internal abstract val targetLib: Property<String>
    @get:Input
    val targetAxes: Map<String, String>
        get() {
            val selected = try {
                CompilationTarget.resolve(target.orNull, targetArch.orNull, targetOS.orNull, targetLib.orNull)
            } catch (failure: CompilationError) {
                throw GradleException(failure.diagnostic.render())
            }
            return mapOf("targetArch" to selected.targetArch, "targetOS" to selected.targetOS, "targetLib" to selected.targetLib)
        }
    @get:Input abstract val defaultCStruct: Property<Boolean>
    @get:Input abstract val noGc: Property<Boolean>
    @get:Input abstract val noRuntime: Property<Boolean>
    @get:Input abstract val noStd: Property<Boolean>
    @get:Input abstract val noExceptions: Property<Boolean>
    @get:Input abstract val singleThreaded: Property<Boolean>
    @get:Input abstract val stackTraces: Property<Boolean>
    @get:Input abstract val gcStress: Property<Boolean>
    @get:Input abstract val optimizeTemporaries: Property<Boolean>
    @get:Input abstract val experimentalTasks: Property<Boolean>
    @get:Input abstract val useKlibCache: Property<Boolean>

    fun dependency(name: String, source: Directory) {
        require(name != "main") { "main is reserved for the application" }
        modules.create(name) { it.directory.set(source) }
    }
}

@CacheableTask
abstract class KZigCompile @Inject constructor(private val workers: WorkerExecutor) : DefaultTask() {
    @get:Nested abstract val options: Property<KZigOptions>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @get:LocalState abstract val klibDirectory: DirectoryProperty

    // PathSensitivity.RELATIVE ignores where an input directory itself lives.
    // An IDE snapshot also needs the roots relative to the build's module.
    @get:Input
    val indexRoots: Map<String, String>
        get() {
            val config = options.get()
            if (!config.emitIndex.get()) return emptyMap()
            val target = outputDirectory.get().asFile.toPath()
            return buildMap {
                indexRelative(config.sourceDirectory.get().asFile.toPath(), target)?.let { put("main", it) }
                for (module in config.modules) {
                    indexRelative(module.directory.get().asFile.toPath(), target)?.let { put(module.name, it) }
                }
            }
        }

    @TaskAction
    fun generate() {
        val config = options.get()
        val modules = config.modules.associate { it.name to it.directory.get().asFile.absolutePath }
        // Each classloader-isolated build loads K2 into the Gradle daemon
        // again. Keep compiler classes out of the consumer daemon's metaspace.
        val queue = workers.processIsolation {}
        queue.submit(CompileAction::class.java) {
            it.source.set(config.sourceDirectory)
            it.modules.set(modules)
            it.output.set(outputDirectory)
            it.baseName.set(config.baseName)
            it.sdk.set(config.sdk)
            it.coreLibrary.set(config.coreLibrary)
            val axes = config.targetAxes
            it.targetArch.set(axes.getValue("targetArch"))
            it.targetOS.set(axes.getValue("targetOS"))
            it.targetLib.set(axes.getValue("targetLib"))
            it.emitHeader.set(config.emitHeader)
            it.emitIndex.set(config.emitIndex)
            it.defaultCStruct.set(config.defaultCStruct)
            it.noGc.set(config.noGc)
            it.noStd.set(config.noStd)
            it.noRuntime.set(config.noRuntime)
            it.noExceptions.set(config.noExceptions)
            it.singleThreaded.set(config.singleThreaded)
            it.stackTraces.set(config.stackTraces)
            it.gcStress.set(config.gcStress)
            it.optimizeTemporaries.set(config.optimizeTemporaries)
            it.experimentalTasks.set(config.experimentalTasks)
            if (config.useKlibCache.get()) it.cache.set(klibDirectory)
        }
    }
}

class KZigPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.pluginManager.apply("base")
        val options = project.extensions.create("kzig", KZigOptions::class.java)
        options.sourceDirectory.convention(project.layout.projectDirectory.dir("src/main/kzig"))
        options.baseName.convention("main")
        options.emitHeader.convention(false)
        options.emitIndex.convention(true)
        options.defaultCStruct.convention(false)
        options.noGc.convention(false)
        options.noRuntime.convention(false)
        options.noStd.convention(false)
        options.noExceptions.convention(false)
        options.singleThreaded.convention(false)
        options.stackTraces.convention(false)
        options.gcStress.convention(false)
        options.optimizeTemporaries.convention(false)
        options.experimentalTasks.convention(false)
        options.useKlibCache.convention(false)
        val compile = project.tasks.register("compileKZig", KZigCompile::class.java) { task ->
            task.group = "build"
            task.description = "Generate Zig source and optional C declarations"
            task.options.set(options)
            task.outputDirectory.convention(project.layout.buildDirectory.dir("generated/kzig"))
            task.klibDirectory.convention(project.layout.buildDirectory.dir("kzig-cache"))
        }
        project.tasks.named("assemble").configure { it.dependsOn(compile) }
    }
}
