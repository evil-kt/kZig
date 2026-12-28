plugins { `java-library` }
group = "org.kzig.sdk"
java { toolchain.languageVersion.set(JavaLanguageVersion.of(21)) }

// The SDK is compiled by the frontend alone. The driver consumes the result
// as a classpath resource, so building the SDK never depends on the CLI.
val builder = configurations.create("sdkBuilder") { isCanBeConsumed = false }
dependencies { add(builder.name, project(":compiler:frontend")) }

val compileStdlib = tasks.register<JavaExec>("compileStdlib") {
    group = "build"
    description = "Check Core expect/actual and compile Kotlin 2.5.0 sources into a kZig KLIB"
    classpath = builder
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    mainClass.set("org.kzig.frontend.stdlib.BuildCoreKt")
    val sources = layout.projectDirectory.dir("src")
    val artifact = layout.buildDirectory.file("sdk/core.klib")
    inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(artifact)
    args(sources.asFile, artifact.get().asFile)
    maxHeapSize = "1g"
}

tasks.processResources {
    from(compileStdlib) { into("kzig/sdk") }
    from("upstream") { into("META-INF/kzig/kotlin") }
}
tasks.jar { archiveBaseName.set("kzig-sdk-core") }
