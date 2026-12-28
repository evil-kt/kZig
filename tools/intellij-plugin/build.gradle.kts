plugins { java }

java { toolchain.languageVersion.set(JavaLanguageVersion.of(25)) }

val ide = file(providers.gradleProperty("kzig.ideaHome").get())
val sdk = fileTree(ide.resolve("lib")) {
    include("intellij.platform.analysis.jar")
    include("intellij.platform.core.jar", "intellij.platform.lang.jar", "intellij.platform.editor.ui.jar")
    include("intellij.platform.editor.jar", "intellij.platform.projectModel.jar", "intellij.platform.core.ui.jar")
    include("intellij.libraries.gson.jar", "intellij.libraries.jetbrains.annotations.jar")
    include("util.jar", "util-8.jar", "util_rt.jar")
}
check(ide.resolve("lib/intellij.platform.lang.jar").isFile) { "kzig.ideaHome must contain the IntelliJ SDK lib directory" }

dependencies {
    compileOnly(sdk)
    testImplementation(sdk)
    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.jupiter:junit-jupiter-api")
    testRuntimeOnly(libs.junit.engine)
    testRuntimeOnly(libs.junit.launcher)
}

val compiler = configurations.create("compiler") { isCanBeConsumed = false }
dependencies { add(compiler.name, project(":tools:cli")) }
val workspace = layout.buildDirectory.dir("fixture/multi")
val stageSources = tasks.register<Sync>("stageSources") {
    from(rootProject.file("tests/testData/index"))
    into(workspace.map { it.dir("src") })
}
val generateFixture = tasks.register<JavaExec>("generateIndexFixture") {
    classpath = compiler
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    mainClass.set("org.kzig.cli.MainKt")
    val input = rootProject.file("tests/testData/inputs/Records.kt")
    val output = layout.buildDirectory.file("fixture/build/generated/kzig/records.zig").get().asFile
    inputs.file(input)
    outputs.dir(output.parentFile)
    args("compile", input, "--emit-index", "-o", output)
    dependsOn(stageSources)
    inputs.dir(workspace.map { it.dir("src") })
    val projectDir = workspace.get().asFile
    val nested = projectDir.resolve("build/generated/kzig/app.zig")
    outputs.dir(nested.parentFile)
    args("--next", projectDir.resolve("src/app"), "--dep", "model=" + projectDir.resolve("src/vendor"),
        "--emit-index", "-o", nested)
}

tasks.test {
    useJUnitPlatform()
    dependsOn(generateFixture)
    inputs.dir(layout.buildDirectory.dir("fixture"))
    systemProperty("kzig.fixture", layout.buildDirectory.dir("fixture").get().asFile)
    systemProperty("kzig.source", rootProject.file("tests/testData/inputs/Records.kt"))
}

tasks.jar { archiveBaseName.set("kzig-inlays") }
val buildPlugin = tasks.register<Zip>("buildPlugin") {
    from(tasks.jar) { into("kzig-inlays/lib") }
    archiveBaseName.set("kzig-inlays")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
}
tasks.assemble { dependsOn(buildPlugin) }

tasks.register<JavaExec>("benchmarkIndex") {
    group = "verification"
    description = "Compare legacy, cold and cached IDE index lookups on local source trees"
    classpath = sourceSets.test.get().runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    mainClass.set("org.kzig.idea.IndexBenchmark")
    args(layout.buildDirectory.dir("index-benchmark").get().asFile)
}
