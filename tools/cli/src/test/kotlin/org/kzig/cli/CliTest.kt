package org.kzig.cli

import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import org.kzig.driver.Compiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.*

class CliTest {
    @TempDir lateinit var root: Path
    private val data = Path(System.getProperty("kzig.testData"))
    private val stdout = ByteArrayOutputStream()
    private val stderr = ByteArrayOutputStream()

    private fun run(vararg args: String): Int {
        stdout.reset()
        stderr.reset()
        return runCli(args.toList(), PrintStream(stdout), PrintStream(stderr))
    }

    @Test fun usageAndBadArgs() {
        assertEquals(0, run("--version"))
        assertContains(stdout.toString(), "kZig 0.1.0-dev")
        assertContains(stdout.toString(), "Kotlin 2.5.0")
        assertEquals(0, run("--help"))
        assertContains(stdout.toString(), "kzig compile")
        assertEquals(2, run("compile", "--unknown"))
        assertEquals(2, run("compile", "-o"))
        assertEquals(2, run("compile"))
        assertEquals(2, run("compile", "a.kt", "-o", "a.kt"))
        assertEquals(1, run("compile", root.resolve("missing.kt").toString()))
        assertContains(stderr.toString(), "cannot read")
    }

    @Test fun coreOptionsArePerInvocationAndDoNotOpenUserPackages() {
        val good = root.resolve("Bits.kt").apply { writeText("fun population(n: Int) = n.countOneBits()") }
        val first = root.resolve("one.zig")
        val next = root.resolve("two.zig")
        assertEquals(2, run("compile",good.toString(),"--sdk=wrong"))
        assertEquals(2, run("compile",good.toString(),"--sdk=core","--sdk","core"))
        assertEquals(2, run("stdlib","-o","out.kt"))
        assertEquals(1, run("compile",good.toString(),"--core-klib","absent.klib"))
        assertEquals(1, run("compile",good.toString(),"--sdk","core","--dump-sdk","-o",first.toString(),
            "--next",good.toString(),"-o",next.toString()))
        assertContains(stdout.toString(),"kzig-actual kotlin.countOneBits")
        assertContains(first.readText(),"@popCount(")
        assertFalse(next.exists())
        val bad = root.resolve("Forged.kt").apply { writeText("package kotlin\nfun replacement() = 42") }
        assertEquals(1, run("compile",bad.toString(),"--sdk=core","-o",first.toString()))
        assertContains(stderr.toString(),"kotlin")
        assertContains(first.readText(),"@popCount(")
    }

    @Test fun splitAxesWorkWithBothTripleOrdersAndResetBetweenJobs() {
        val src = data.resolve("inputs/Sample.kt").toString()
        val targets = listOf(
            listOf("--targetOs=linux", "--targetArch=aarch64", "--targetLib=glibc"),
            listOf("--target-arch", "arm64", "--target-os", "LINUX", "--target-lib", "gnu"),
            listOf("--target", "linux-aarch64-glibc"),
            listOf("--target=aarch64-linux-gnu"),
            listOf("--targetOS", "windows", "--targetArch", "amd64", "--targetLib", "gcc"),
            emptyList(),
        )
        val args = buildList {
            add("compile")
            for ((i, target) in targets.withIndex()) {
                if (i > 0) add("--next")
                addAll(listOf(src, "--emit-index", "--dump-capabilities", "-o", root.resolve("$i/test.zig").toString()))
                addAll(target)
            }
        }
        assertEquals(0, run(*args.toTypedArray()), stderr.toString())
        for (name in listOf("test.zig", "test.kzig.json")) {
            for (i in 1..3) assertEquals(root.resolve("0/$name").readText(), root.resolve("$i/$name").readText())
        }
        assertContains(root.resolve("4/test.zig").readText(), "x86_64-windows-gnu")
        assertContains(root.resolve("4/test.kzig.json").readText(), "\"targetLib\": \"gcc\"")
        assertEquals(data.resolve("expected/sample.zig").readText(), root.resolve("5/test.zig").readText())
        assertContains(stdout.toString(), "targetArch=aarch64\ntargetOS=linux\ntargetLib=glibc")
    }

    @Test fun malformedTargetOptionsAreUsageErrors() {
        val src = data.resolve("inputs/Sample.kt").toString()
        val out = root.resolve("keep.zig")
        out.writeText("keep")
        for (bad in listOf(
            listOf("--targetOS=linux", "--targetOs=linux"),
            listOf("--target", "native", "--target-arch=amd64"),
            listOf("--targetArch=amd64", "--target-arch=x86_64"),
            listOf("--targetLib=msvc", "--targetOS=linux"),
            listOf("--target", "aarch64-windows", "--target=windows-arm64"),
            listOf("--targetTriple=macos-arm64"),
            listOf("--target-arch="), listOf("--target-lib"), listOf("--targetOS", "--no-gc"),
        )) {
            assertEquals(2, run("compile", src, "-o", out.toString(), *bad.toTypedArray()), bad.toString())
            assertContains(stderr.toString(), "kzig:")
            assertEquals("keep", out.readText())
        }
    }

    @Test fun isolatedJobsUseTheSameProcessAndStopBeforeLaterOutputs() {
        val sample = data.resolve("inputs/Sample.kt").toString()
        val bad = data.resolve("inputs/Invalid.kt").toString()
        val first = root.resolve("a.zig")
        val second = root.resolve("b.zig")
        val last = root.resolve("other.zig")
        assertEquals(2, run("compile", sample, "-o", first.toString(), "--next"))
        assertFalse(first.exists())
        assertEquals(2, run("compile", sample, "--next", sample, "-o", second.toString()))
        assertEquals(0, run("compile", sample, "--emit-header", "-o", first.toString(),
            "--next", sample, "-o", second.toString()))
        assertEquals(first.readText(), second.readText())
        assertTrue(root.resolve("a.h").isRegularFile())
        assertFalse(root.resolve("b.h").exists())
        second.writeText("previous")
        assertEquals(1, run("compile", sample, "-o", first.toString(), "--next", bad, "-o", second.toString(),
            "--next", sample, "-o", last.toString()))
        assertContains(stderr.toString(), "stopped at job 2 of 3")
        assertEquals("previous", second.readText())
        assertFalse(last.exists())
        assertEquals(data.resolve("expected/sample.zig").readText(), first.readText())
    }

    @Test fun preservesGoodOutput() {
        val output = root.resolve("source with spaces.zig")
        output.writeText("good")
        for (case in listOf("Invalid", "TypeError")) {
            val code = run("compile", data.resolve("inputs/$case.kt").toString(), "-o", output.toString())
            assertEquals(1, code)
            assertContains(stderr.toString().lowercase(), data.resolve("diagnostics/$case.txt").readText().trim().lowercase())
            assertEquals("good", output.readText())
        }
        val valid = data.resolve("inputs/Sample.kt").toString()
        assertEquals(1, run("compile", valid, "-o", output.resolve("bad.zig").toString()))
        assertContains(stderr.toString(), "I/O error")
        val directory = root.resolve("folder.zig").createDirectory()
        assertEquals(1, run("compile", valid, "-o", directory.toString()))
        assertEquals(setOf(output, directory), root.listDirectoryEntries().toSet())
        assertEquals(0, run("compile", valid, "-o", output.toString()))
        assertEquals(data.resolve("expected/sample.zig").readText(), output.readText())
    }

    @Test fun headerAndSourcePublishedTogether() {
        val folder = root.resolve("bundle").createDirectory()
        val source = folder.resolve("main.zig")
        source.writeText("previous")
        val header = folder.resolve("main.h").createDirectory()
        val input = data.resolve("inputs/Sample.kt").toString()
        assertEquals(2, run("compile", input, "--emit-header"))
        assertEquals(1, run("compile", input, "-o", folder.toString(), "--emit-header"))
        assertEquals("previous", source.readText())
        assertTrue(header.isDirectory())
        header.deleteExisting()
        assertEquals(0, run("compile", input, "-o", folder.toString(), "--emit-header"))
        assertContains(header.readText(), "int32_t kt_add(int32_t a, int32_t b);")
        assertContains(header.readText(), "import Sample.kt:6")
        assertEquals(data.resolve("expected/sample.zig").readText(), source.readText())
        assertEquals(2, folder.listDirectoryEntries().size)
    }

    @Test fun layoutIndexUsesProjectRelativeSourcesAndRelocates() {
        val project = root.resolve("portable project")
        val source = project.resolve("my sources").createDirectories().resolve("Sample.kt")
        data.resolve("inputs/Sample.kt").copyTo(source)
        val target = project.resolve("build/generated/kzig")
        val cache = root.resolve("cache")
        fun generate(input: Path, output: Path): String {
            assertEquals(0, run("compile", input.toString(), "--emit-index", "--cache", cache.toString(),
                "-o", output.toString()), stderr.toString())
            return output.resolve("main.kzig.json").readText()
        }
        val initial = generate(source, target)
        assertContains(initial, "\"projectPath\": \"my sources/Sample.kt\"")
        assertFalse(initial.contains(root.toString()))
        val moved = root.resolve("another project")
        val copy = moved.resolve("my sources").createDirectories().resolve("Sample.kt")
        source.copyTo(copy)
        assertEquals(initial, generate(copy, moved.resolve("build/generated/kzig")))
        assertContains(stderr.toString(), "hit: ")
        val different = project.resolve("renamed").createDirectories().resolve("Sample.kt")
        source.copyTo(different)
        assertContains(generate(different, target), "\"projectPath\": \"renamed/Sample.kt\"")
        assertContains(stderr.toString(), "reuse: ")
        assertEquals(initial, generate(source, target))
        assertContains(stderr.toString(), "hit: ")
        assertFalse(generate(copy, target).contains("projectPath"))
        assertFalse(generate(source, project.resolve("out")).contains("projectPath"))
    }

    @Test fun realDistributionOutsideCheckout() {
        val folder = root.resolve("other work dir").createDirectory()
        val source = data.resolve("inputs/Sample.kt").copyTo(folder.resolve("Sample.kt"))
        val log = root.resolve("cli.log")
        val script = System.getProperty("kzig.executable")
        val builder = ProcessBuilder(script, "compile", "Sample.kt", "-o", "build dir/out.zig", "--dump-fir", "--dump-ir")
            .directory(folder.toFile()).redirectErrorStream(true).redirectOutput(log.toFile())
        builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
        if (File.separatorChar == '/') builder.environment()["PATH"] = "/usr/bin:/bin"
        val process = builder.start()
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("timeout waiting for CLI")
        }
        assertEquals(0, process.exitValue(), log.readText())
        val api = Compiler().compile(CompilationRequest(listOf(SourceInput("Sample.kt", source.readText()))))
        assertEquals(api.outputs.single().content, folder.resolve("build dir/out.zig").readText())
        assertContains(log.readText(), "--- FIR ---")
        assertContains(log.readText(), "--- IR ---")
        assertFalse(folder.toFile().walk().any { it.extension == "class" })
    }
}
