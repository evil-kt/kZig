// Host checks always run without Zig. The native lanes explicitly consume
// the same installation a user would invoke from a shell.
val compilerJava = extensions.getByType<JavaToolchainService>().launcherFor {
    languageVersion.set(JavaLanguageVersion.of(21))
}
val launcher = if (File.separatorChar == '/') "kzig" else "kzig.bat"
val cli = rootDir.resolve("tools/cli/build/install/kzig/bin/$launcher")
val python = providers.environmentVariable("PYTHON").orElse("python3")
val zig = providers.gradleProperty("kzig.zig").orElse(providers.environmentVariable("ZIG")).orElse("zig")
val bootFirmware = providers.gradleProperty("kzig.boot").orNull == "true"

fun registerVerification(name: String, script: String, vararg args: String) = tasks.register<Exec>(name) {
    group = "verification"
    workingDir(rootDir)
    commandLine(python.get(), "-u", script, *args)
    environment("KZIG", cli.absolutePath)
    environment("JAVA_HOME", compilerJava.get().metadata.installationPath.asFile.absolutePath)
    environment("ZIG", zig.get())
    environment("ZIG_GLOBAL_CACHE_DIR", providers.environmentVariable("ZIG_GLOBAL_CACHE_DIR")
        .orElse(rootDir.resolve(".kzig/cache").absolutePath).get())
    environment("ZIG_LOCAL_CACHE_DIR", providers.environmentVariable("ZIG_LOCAL_CACHE_DIR")
        .orElse(rootDir.resolve(".kzig/local").absolutePath).get())
    if (script != "tests/docs/check.py") dependsOn(":tools:cli:installDist")
}

val docs = registerVerification("checkDocs", "tests/docs/check.py")
val dist = registerVerification("checkDistribution", "tests/distribution/run.py")
dist.configure { dependsOn(":tools:cli:distZip") }
val native = registerVerification("checkNative", "tests/native/run.py")
val ast = registerVerification("checkZigAst", "tests/native/run.py", "--zig-ast")
ast.configure { description = "Compare both Zig backends, replay native ASTs and execute the native suite" }
val direct = registerVerification("checkZigDirect", "tests/native/run.py", "--zig-direct")
val directCli = registerVerification("checkZigDirectCli", "tests/native/direct_build.py")
val zigInterop = registerVerification("checkZigInterop", "tests/native/zig_interop.py")
val zigProjections = registerVerification("checkZigProjections", "tests/native/zig_projections.py")
zigInterop.configure { dependsOn(zigProjections) }
val runtimeZir = registerVerification("checkRuntimeZir", "tests/native/runtime_cache.py")
val driverInjection = registerVerification("checkDriverInjection", "tests/native/driver_injection.py")
direct.configure {
    description = "Verify the standalone driver and run the native suite from indexed trees"
    dependsOn(directCli, runtimeZir, driverInjection, zigInterop)
}
val directStress = registerVerification("checkZigDirectGcStress", "tests/native/run.py", "--zig-direct")
directStress.configure {
    description = "Run the standalone driver with collection at each eligible allocation"
    environment("KZIG_GC_STRESS", "1")
    mustRunAfter(direct)
}
val stress = registerVerification("checkGcStress", "tests/native/run.py")
stress.configure {
    environment("KZIG_GC_STRESS", "1")
    mustRunAfter(native)
}
val coreSdk = registerVerification("checkCoreSdk", "tests/sdk/run.py")
coreSdk.configure { description = "Rebuild the bundled Core KLIB and compare executed SDK calls with Kotlin/JVM" }
val differential = registerVerification("checkDifferential", "tests/differential/run.py")
val profiles = registerVerification("checkProfiles", "tests/platform/profiles.py")
val targets = registerVerification("checkTargets", "tests/platform/targets.py")
val hostedArgs = buildList {
    if (providers.gradleProperty("kzig.linuxBoot").orNull == "true") add("--linux-boot")
    if (providers.gradleProperty("kzig.rosetta").orNull == "true") add("--rosetta")
}
val hosted = registerVerification("checkHosted", "tests/platform/hosted.py", *hostedArgs.toTypedArray())
val platforms = if (bootFirmware) {
    registerVerification("checkPlatforms", "tests/platform/run.py", "--boot")
} else {
    registerVerification("checkPlatforms", "tests/platform/run.py")
}

val corePlatforms = registerVerification("checkCorePlatforms", "tests/platform/run.py",
    *if (bootFirmware) arrayOf("--core", "--boot") else arrayOf("--core"))
corePlatforms.configure { mustRunAfter(platforms, coreSdk) }
val isolatedPlatforms = registerVerification("checkIsolatedPlatforms", "tests/platform/run.py",
    *if (bootFirmware) arrayOf("--isolated", "--boot") else arrayOf("--isolated"))
isolatedPlatforms.configure { mustRunAfter(platforms, corePlatforms, coreSdk) }

val reportArgs = buildList {
    add("--version")
    add(project.version.toString())
    if (bootFirmware) add("--boot")
    if ("--linux-boot" in hostedArgs) add("--linux-boot")
    if (findProject(":tools:intellij-plugin") != null) add("--idea")
}
registerVerification("verifyKZig", "tests/verification/report.py", *reportArgs.toTypedArray()).configure {
    description = "Run host, archive, driver, native, GC pressure, JVM differential and cross-target checks"
    dependsOn("check", "sourceZip", docs, dist, native, stress, direct, directStress, coreSdk, differential,
        profiles, targets, platforms, corePlatforms, isolatedPlatforms, hosted)
    if ("--idea" in reportArgs) dependsOn(":tools:intellij-plugin:buildPlugin")
    outputs.files("build/reports/kzig/summary.md", "build/reports/kzig/evidence.json")
    outputs.upToDateWhen { false }
}

// Ant excludes .gitignore before Gradle's copy spec runs. Stage the
// contents under a regular name and restore the original name in the ZIP.
val filterDirectory = layout.buildDirectory.dir("source-filters")
val sourceFilters = listOf("", "examples/gradle/").associateWith { prefix ->
    providers.fileContents(layout.projectDirectory.file(prefix + ".gitignore")).asText
}
val stageSourceFilters = tasks.register("stageSourceFilters") {
    val files = sourceFilters
    val directory = filterDirectory.get().asFile
    files.entries.forEachIndexed { i, (_, text) -> inputs.property("filter$i", text) }
    outputs.dir(directory)
    doLast {
        for ((prefix, text) in files) {
            val path = directory.resolve(prefix + "ignore.txt")
            path.parentFile.mkdirs()
            path.writeText(text.get())
        }
    }
}

tasks.register<Zip>("sourceZip") {
    group = "distribution"
    description = "Package kZig sources, tests, documentation and the wrapper"
    archiveBaseName.set("kzig")
    archiveVersion.set(project.version.toString())
    archiveClassifier.set("source")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    into("kZig") {
        from(rootDir) {
            include("README.md", "TODO.md", "gradle.properties", "*.gradle.kts", "gradlew.bat")
            include("gradle/**", "compiler/**", "sdk/**", "tools/**", "runtime/**", "examples/**", "tests/**", "docs/**")
            exclude("**/build/**", "**/.gradle/**", "**/.idea/**", "**/.kotlin/**", "**/.kzig/**")
            exclude("**/__pycache__/**", "**/.DS_Store", "**/*.iml", "**/local.properties", "**/.gitignore")
        }
        from(stageSourceFilters) {
            include("ignore.txt", "examples/gradle/ignore.txt")
            rename { ".gitignore" }
        }
        from(rootDir.resolve("gradlew")) {
            filePermissions { unix("rwxr-xr-x") }
        }
    }
}

val rebuildArgs = buildList {
    add("--version")
    add(project.version.toString())
    providers.gradleProperty("kzig.ideaHome").orNull?.let {
        add("--idea-home")
        add(file(it).absolutePath)
    }
}
registerVerification("checkRebuild", "tests/distribution/rebuild.py", *rebuildArgs.toTypedArray()).configure {
    description = "Verify the source archive by rebuilding under a fresh path without network or build cache"
    dependsOn("sourceZip", ":tools:cli:distZip")
    if ("--idea-home" in rebuildArgs) dependsOn(":tools:intellij-plugin:buildPlugin")
    outputs.files("build/reports/kzig/rebuild.log", "build/reports/kzig/rebuild.json")
    outputs.upToDateWhen { false }
}
