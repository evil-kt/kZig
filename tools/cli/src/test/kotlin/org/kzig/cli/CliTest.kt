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

    @Test fun directAndNativeOptionsAreScopedToTheCurrentJob() {
        val src = data.resolve("inputs/Sample.kt").toString()
        val tree = root.resolve("one/app.kza")
        val normal = root.resolve("two/app.zig")
        assertEquals(0, run("compile", src, "--zig-backend=direct", "--emit-header", "-o", tree.toString(),
            "--next", src, "-o", normal.toString()), stderr.toString())
        assertTrue(tree.readText().startsWith("kzig-ast-v3 mt:\n"))
        assertTrue(tree.resolveSibling("app.h").isRegularFile())
        assertFalse(tree.resolveSibling("app.zig").exists())
        assertFalse(normal.resolveSibling("app.kza").exists())
        assertEquals(2, run("compile", src, "--zig-backend=direct", "-o", normal.toString()))
        assertEquals(2, run("build-obj", src))
        assertEquals(2, run("build-obj", src, "--zig-backend=source", "-o", "bad.o"))
        assertEquals(2, run("build-exe", src, "-O", "wrong", "-o", "bad"))
        assertEquals(2, run("build-lib", tree.toString(), "--emit-header", "-o", "bad.a"))
    }

    @Test fun astIsExplicitAndPublicationIsAtomicAcrossJobs() {
        val src = data.resolve("inputs/Sample.kt").toString()
        val tree = root.resolve("tree.zig")
        val ordinary = root.resolve("normal.zig")
        assertEquals(2, run("compile", src, "--zig-backend=ast"))
        assertEquals(2, run("compile", src, "--zig-backend=native"))
        assertEquals(2, run("compile", src, "--zig-backend=source", "--zig-backend=source"))
        assertEquals(0, run("compile", src, "--zig-backend", "ast", "-o", tree.toString(),
            "--next", src, "-o", ordinary.toString()), stderr.toString())
        assertEquals(tree.readText(), ordinary.readText())
        assertTrue(root.resolve("tree.kzast").readText().startsWith("kzig-ast-v1\n"))
        assertFalse(root.resolve("normal.kzast").exists())
        val conflict = root.resolve("old.zig").apply { writeText("last valid output") }
        root.resolve("old.kzast").createDirectory()
        assertEquals(1, run("compile", src, "--zig-backend=ast", "-o", conflict.toString()))
        assertEquals("last valid output", conflict.readText())
    }

    @Test fun partialSpecializationIsExplicitAndResetsBetweenJobs() {
        val src = data.resolve("inputs/Partial.kt").toString()
        assertEquals(2, run("compile", src, "--partial-specialization", "--no-generic-tracking"))
        val on = root.resolve("on/main.zig")
        val normal = root.resolve("normal/main.zig")
        val off = root.resolve("off/main.zig")
        assertEquals(0, run("compile", src, "--partial-specialization", "--dump-analysis", "-o", on.toString(),
            "--next", src, "-o", normal.toString(),
            "--next", src, "--no-partial-specialization", "-o", off.toString()), stderr.toString())
        assertContains(stdout.toString(), "partial specialization helpers=5")
        assertEquals(5, Regex("noinline fn kzt_partial_").findAll(on.readText()).count())
        assertFalse("kzt_partial_" in normal.readText())
        assertEquals(off.readText(), normal.readText())
    }

    @Test fun profilingUsesDemandUnlessAllRegionsAreExplicitlyRequested() {
        val src = data.resolve("inputs/Sharing.kt").toString()
        val full = root.resolve("full/main.zig")
        val demand = root.resolve("demand/main.zig")
        assertEquals(0, run("compile", src, "--analyze-regions", "--partial-specialization", "--dump-analysis",
            "--emit-index", "-o", full.toString(), "--next", src, "--partial-specialization", "--profile-regions",
            "--dump-analysis", "--emit-index", "-o", demand.toString()), stderr.toString())
        val log = stdout.toString()
        assertContains(log, "region selection mode=full templates=9 analyzed=9 skipped=0")
        assertContains(log, "region selection mode=demand templates=9 analyzed=0 skipped=9")
        assertContains(log, "regionTimeNs=")
        assertEquals(full.readText(), demand.readText())
        val index = root.resolve("demand/main.kzig.json").readText()
        assertContains(index, "regionSelection")
        assertFalse("regionTimeNs" in index)
    }

    @Test fun regionFlagsAreLocalToEachJobAndDoNotChangeCodegen() {
        val src = data.resolve("inputs/Sharing.kt").toString()
        assertEquals(2, run("compile", src, "--analyze-regions", "--no-generic-tracking"))
        val on = root.resolve("on/app.zig")
        val profiled = root.resolve("profile/app.zig")
        val off = root.resolve("off/app.zig")
        assertEquals(0, run("compile", src, "--analyze-regions", "--dump-analysis", "--emit-index", "-o", on.toString(),
            "--next", src, "--profile-regions", "--emit-index", "-o", profiled.toString(),
            "--next", src, "--emit-index", "-o", off.toString()), stderr.toString())
        assertEquals(1, Regex("regionTimeNs=").findAll(stdout.toString()).count())
        assertContains(stdout.toString(), "RegionStats(")
        assertEquals(off.readText(), on.readText())
        assertEquals(on.readText(), profiled.readText())
        val index = root.resolve("on/app.kzig.json").readText()
        assertContains(index, "specializationRegions")
        assertEquals(index, root.resolve("profile/app.kzig.json").readText())
        assertFalse("specializationRegions" in root.resolve("off/app.kzig.json").readText())
    }

    @Test fun dependencyTrackingFlagsAreLocalToEachJob() {
        val src = data.resolve("inputs/Sharing.kt").toString()
        assertEquals(2, run("compile", src, "--profile-generics", "--no-generic-tracking"))
        assertContains(stderr.toString(), "requires generic tracking")
        val off = root.resolve("off/test.zig")
        val measured = root.resolve("profile/test.zig")
        val normal = root.resolve("normal/test.zig")
        assertEquals(0, run("compile", src, "--no-generic-tracking", "--emit-index", "-o", off.toString(),
            "--next", src, "--profile-generics", "--emit-index", "-o", measured.toString(),
            "--next", src, "--emit-index", "-o", normal.toString()), stderr.toString())
        assertEquals(1, Regex("dependencyTimeNs=").findAll(stdout.toString()).count())
        assertEquals(off.readText(), normal.readText())
        assertEquals(measured.readText(), normal.readText())
        val index = root.resolve("normal/test.kzig.json").readText()
        assertContains(index, "genericDependencies")
        assertEquals(index, root.resolve("profile/test.kzig.json").readText())
        assertFalse("genericDependencies" in root.resolve("off/test.kzig.json").readText())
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

    @Test fun zigModulesArePublishedWithTheApplicationAndInputsAreProtected() {
        val src = root.resolve("inputs").createDirectory()
        val module = src.resolve("numbers.zig")
        val impl = "pub fn answer() i32 { return 42; }"
        module.writeText(impl)
        val kt = src.resolve("App.kt")
        kt.writeText("import zig.numbers.answer\n@kzig.CExport fun result() = answer()")
        val target = root.resolve("out/app.zig")
        assertEquals(0, run("compile", src.toString(), "-o", target.toString()), stderr.toString())
        val companion = target.parent.listDirectoryEntries("kzig_import_*.zig").single()
        assertContains(target.readText(), """@import("${companion.name}").answer()""")
        assertEquals(impl, companion.readText())
        assertEquals(1, run("compile", kt.toString(), module.toString(), "-o", module.toString()))
        assertContains(stderr.toString(), "replace a Zig source")
        assertEquals(impl, module.readText())
        val before = target.readText()
        module.writeText("pub fn answer() bool { return true; }")
        kt.writeText("fun test(): Int = zig.numbers.answer()")
        assertEquals(1, run("compile", src.toString(), "-o", target.toString()))
        assertEquals(before, target.readText())
        assertEquals(impl, companion.readText())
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
