package org.kzig.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class ConsumerTest {
    @TempDir lateinit var folder: File

    @Test fun coreSdkIsDeliveredToTheWorker() {
        folder.resolve("settings.gradle.kts").writeText("rootProject.name = \"sdk-consumer\"")
        folder.resolve("build.gradle.kts").writeText("""
            plugins { id("org.kzig") }
            kzig { sdk.set(providers.gradleProperty("sdk")) }
        """.trimIndent())
        val input = folder.resolve("src/main/kzig/Api.kt")
        input.parentFile.mkdirs()
        input.writeText("import kzig.CExport\n@CExport fun answer(n: Int) = n.countOneBits()")
        assertEquals(TaskOutcome.SUCCESS, consumer(folder, "compileKZig", "-Psdk=core").build().task(":compileKZig")?.outcome)
        val output = folder.resolve("build/generated/kzig/main.zig")
        assertContains(output.readText(), "@popCount(")
        assertContains(output.resolveSibling("main.kzig.json").readText(), "kzig-actual")
        assertEquals(TaskOutcome.UP_TO_DATE,consumer(folder, "compileKZig", "-Psdk=core").build().task(":compileKZig")?.outcome)
        consumer(folder, "compileKZig", "-Psdk=none").buildAndFail()
        assertContains(output.readText(), "@popCount(")
    }

    // TestKit starts the next build immediately after modifying a fixture.
    // Re-snapshot these inputs instead of depending on asynchronous OS events.
    // Keep incremental execution and the configuration cache enabled.
    private fun consumer(project: File, task: String, vararg options: String) = GradleRunner.create()
        .withProjectDir(project).withPluginClasspath()
        .withArguments(listOf(task, "--configuration-cache", "--max-workers=2", "--offline",
            "--no-watch-fs", "--no-build-cache", "--info") + options)

    @Test fun zigBodyChangesReplaceOnlyOwnedImportFiles() {
        folder.resolve("settings.gradle").writeText("rootProject.name = 'zig-imports'")
        folder.resolve("build.gradle").writeText("plugins { id 'org.kzig' }\nkzig { useKlibCache = true }")
        val sources = folder.resolve("src/main/kzig").apply { mkdirs() }
        sources.resolve("Main.kt").writeText("@kzig.CExport fun run(x: Int) = zig.math.scale(x)")
        val zig = sources.resolve("math.zig")
        val output = folder.resolve("build/generated/kzig")
        fun build(factor: Int): File {
            zig.writeText("pub fn scale(x: i32) i32 { return x *% $factor; }")
            val result = consumer(folder, "compileKZig").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":compileKZig")?.outcome)
            val imported = output.listFiles()!!.single { it.name.startsWith("kzig_import_") }
            assertContains(output.resolve("main.zig").readText(), imported.name)
            assertEquals(zig.readText(), imported.readText())
            return imported
        }
        val old = build(3)
        val current = build(4)
        assertNotEquals(old, current)
        assertFalse(old.exists())
    }

    @Test fun normalizedAxesAreTaskInputs() {
        val source = folder.resolve("src/main/kzig/Main.kt")
        source.parentFile.mkdirs()
        source.writeText("import kzig.CExport\n@CExport fun answer(x: Int) = x + 2")
        folder.resolve("settings.gradle.kts").writeText("rootProject.name = \"targets\"")
        // Vary only project properties, keeping the build script and task classpath fixed.
        folder.resolve("build.gradle.kts").writeText("""
            plugins { id("org.kzig") }
            kzig {
                target.set(providers.gradleProperty("triple"))
                targetArch.set(providers.gradleProperty("arch"))
                targetOs.set(providers.gradleProperty("os"))
                targetLib.set(providers.gradleProperty("lib"))
                check(targetOS === targetOs)
            }
        """.trimIndent())
        fun configure(vararg properties: String) =
            consumer(folder, "compileKZig", *properties.map { "-P$it" }.toTypedArray())
        val output = folder.resolve("build/generated/kzig/main.zig")
        fun checkTarget(name: String, vararg properties: String, outcome: TaskOutcome = TaskOutcome.SUCCESS) {
            val result = configure(*properties).build()
            assertEquals(outcome, result.task(":compileKZig")?.outcome,
                "target $name, inputs ${properties.toList()}\n${result.output.takeLast(3000)}")
            assertContains(output.readText(), "kZig expects $name")
        }
        checkTarget("aarch64-linux-gnu", "triple=linux-aarch64-glibc")
        checkTarget("aarch64-linux-gnu", "os=Linux", "arch=ARM64", "lib=glibc", outcome = TaskOutcome.UP_TO_DATE)
        checkTarget("aarch64-linux-musl", "os=linux", "arch=aarch64", "lib=musl")
        checkTarget("armv8a-linux-musl", "triple=armv8a-linux-musl")
        assertContains(output.readText(), "-mcpu=generic+v8a")
        checkTarget("x86_64-uefi", "os=UEFI", "arch=amd64", "lib=none")
        val saved = output.readText()
        val bad = configure("os=windows", "lib=glibc").buildAndFail()
        assertContains(bad.output, "unsupported targetLib")
        assertEquals(saved, output.readText())
    }

    @Test fun compileReuseAndRejectAnInvalidEdit() {
        val project = folder.resolve("consumer with spaces").apply { mkdirs() }
        project.resolve("settings.gradle").writeText("rootProject.name = 'consumer'")
        project.resolve("build.gradle").writeText("""
            plugins { id 'org.kzig' }
            kzig {
                baseName = 'demo'
                emitHeader = true
                dependency('lib', layout.projectDirectory.dir('lib'))
            }
        """.trimIndent())
        val main = project.resolve("src/main/kzig/Main.kt")
        val lib = project.resolve("lib/Value.kt")
        main.parentFile.mkdirs()
        lib.parentFile.mkdirs()
        main.writeText("import kzig.*\n@NoThrow @NoBlock @NoShared @CExport fun answer(x: Int) = lib.compute(x)")
        lib.writeText("package lib\nfun compute(x: Int) = x + 2")

        fun runner() = consumer(project, "assemble", "--stacktrace")

        val output = project.resolve("build/generated/kzig")
        val zig = output.resolve("demo.zig")
        assertEquals(TaskOutcome.SUCCESS, runner().build().task(":compileKZig")?.outcome)
        assertContains(zig.readText(), "@as(i32, 2)")
        assertContains(output.resolve("demo.h").readText(), "int32_t answer")
        val index = output.resolve("demo.kzig.json")
        assertContains(index.readText(), "\"projectPath\": \"lib/Value.kt\"")
        assertContains(index.readText(), "\"projectPath\": \"src/main/kzig/Main.kt\"")
        assertFalse(index.readText().contains(project.absolutePath))
        val again = runner().build()
        assertEquals(TaskOutcome.UP_TO_DATE, again.task(":compileKZig")?.outcome)
        assertContains(again.output, "Reusing configuration cache")
        val copy = project.resolve("vendor/renamed")
        lib.parentFile.copyRecursively(copy)
        val script = project.resolve("build.gradle")
        val initial = script.readText()
        script.writeText(initial.replace("dir('lib')", "dir('vendor/renamed')"))
        assertEquals(TaskOutcome.SUCCESS, runner().build().task(":compileKZig")?.outcome)
        assertContains(index.readText(), "\"projectPath\": \"vendor/renamed/Value.kt\"")
        script.writeText(initial)
        assertEquals(TaskOutcome.SUCCESS, runner().build().task(":compileKZig")?.outcome)
        assertContains(index.readText(), "\"projectPath\": \"lib/Value.kt\"")
        lib.writeText("package lib\nfun compute(x: Int) = x + 3")
        assertEquals(TaskOutcome.SUCCESS, runner().build().task(":compileKZig")?.outcome)
        val good = zig.readText()
        assertContains(good, "@as(i32, 3)")
        val goodIndex = index.readText()
        val header = output.resolve("demo.h")
        val goodHeader = header.readText()
        for (constraint in listOf("NoThrow", "NoBlock", "NoShared")) assertContains(goodIndex, constraint)
        // A dependency edit can invalidate a caller's constraint without
        // changing its signature. Keep the last successful outputs together.
        lib.writeText("package lib\nfun compute(x: Int) = 42 / x")
        val rejected = runner().buildAndFail()
        assertContains(rejected.output, "violated @NoThrow on answer")
        assertContains(rejected.output, "answer -> lib.compute -> integer divide")
        assertEquals(good, zig.readText())
        assertEquals(goodHeader, header.readText())
        assertEquals(goodIndex, index.readText())
        lib.writeText("package lib\ninternal fun compute(x: Int) = x + 3")
        val failure = runner().buildAndFail()
        assertContains(failure.output, "cannot access internal")
        assertEquals(good, zig.readText())
        lib.writeText("package lib\nfun compute(x: Int) = x + 4")
        val custom = output.resolve("custom.h").apply { writeText("owned by user") }
        project.resolve("build.gradle").appendText("\nkzig { baseName = 'next'; emitHeader = false; emitIndex = false }")
        assertEquals(TaskOutcome.SUCCESS, runner().build().task(":compileKZig")?.outcome)
        assertTrue(output.resolve("next.zig").isFile)
        assertFalse(output.resolve("demo.h").exists())
        assertFalse(output.resolve("demo.kzig.json").exists())
        assertFalse(zig.exists())
        assertEquals("owned by user", custom.readText())
    }
}
