plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies { implementation(project(":compiler:driver")) }

application {
    applicationName = "kzig"
    mainClass.set("org.kzig.cli.MainKt")
}

distributions {
    main {
        distributionBaseName.set("kzig")
        contents {
            from(rootProject.file("tools/native/prepare.py")) { into("share/kzig/ast") }
            from(rootProject.file("tools/native/driver")) {
                include("*.zig")
                into("share/kzig/ast/driver")
            }
            from(rootProject.file("compiler/backend/zig/src/main/zig")) {
                include("*.zig")
                into("share/kzig/ast")
            }
        }
    }
}

tasks.test {
    dependsOn(tasks.installDist)
    val executable = if (File.separatorChar == '/') "kzig" else "kzig.bat"
    systemProperty("kzig.executable", layout.buildDirectory.file("install/kzig/bin/$executable").get().asFile.absolutePath)
    inputs.dir(rootProject.file("tests/testData"))
    inputs.dir(tasks.installDist.map { it.destinationDir })
}

tasks.processResources {
    val release = mapOf("kzigVersion" to project.version.toString(), "kotlinVersion" to libs.versions.kotlin.get())
    inputs.properties(release)
    filesMatching("kzig-version.txt") { expand(release) }
}
