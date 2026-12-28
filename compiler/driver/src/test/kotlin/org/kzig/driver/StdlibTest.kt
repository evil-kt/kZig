package org.kzig.driver

import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

class StdlibTest {
    @TempDir lateinit var root: Path
    private val compiler = Compiler()
    private fun compile(text: String, sdk: Sdk = Sdk.CORE, klib: Path? = null, cache: Boolean = false,
                        profile: Profile = Profile(sdk = sdk)) =
        compiler.compile(CompilationRequest(listOf(SourceInput("App.kt", text)),
            CompilerOptions(profile = profile, coreLibrary = klib?.toString(), dumpSdk = true, dumpCapabilities = true,
                emitHeader = true, emitIndex = true, cacheDirectory = if (cache) root.resolve("cache").toString() else null)))
    private val count = "import kzig.CExport\n@CExport fun probe(x: Int) = x.countOneBits()"

    @Test fun sdkIsIndependentOfTargetAndRuntime() {
        val scalar = compile(count, profile = Profile(sdk = Sdk.CORE, target = "armv8a-uefi",
            runtime = false, gc = false, exceptions = false, threads = false))
        assertTrue(scalar.success,scalar.diagnostics.toString())
        val zig = scalar.outputs.first().content
        assertContains(zig, "@popCount(")
        assertFalse("kzt_GC" in zig || "kzt_std" in zig || "kzt_Ref" in zig)
        assertContains(scalar.dumps.getValue("capabilities"),"runtime=none")
        val report = scalar.dumps.getValue("sdk")
        assertContains(report, "kzig-actual kotlin.countOneBits(this:kotlin.Int)")
        assertFalse("kotlin.Long" in report)
        assertFalse("kzPop" in scalar.outputs[1].content)
        assertContains(scalar.outputs.last().content,"\"sdk\": \"core\"")
        assertFalse(compile(count,Sdk.NONE).success)
        val io = "fun main() { println(42) }"
        assertTrue(compile(io,Sdk.STD).success)
        assertContains(compile(io).diagnostics.first { it.severity == Severity.ERROR }.message, "--sdk=core")
    }

    @Test fun packageAndInternalAccessStayIsolated() {
        val bad = listOf("package kotlin.collections\nfun forged() = 3",
            "import kotlin.internal.InlineOnly\n@InlineOnly inline fun internalAnnotation() = 0",
            "fun leak() = kotlin.kzPop32(8)",
            "fun leak() = kzig.stdlib.kotlin.kzPop32(8)")
        for (text in bad) {
            val result = compile(text)
            assertTrue(result.diagnostics.any { it.severity == Severity.ERROR && it.stage in setOf(Stage.K2, Stage.FIR) },
                result.diagnostics.toString())
            assertTrue(result.outputs.isEmpty())
        }
        val own = compile("fun Int.countOneBits(): Int = 19\nfun test(n: Int): Int = n.countOneBits()")
        assertTrue(own.success, own.diagnostics.toString())
        assertContains(own.dumps.getValue("sdk"), "selected=0")
        assertFalse("@popCount" in own.outputs.first().content)
        assertContains(own.outputs.first().content, "@as(i32, 19)")
    }

    @Test fun exactOverloadsAndForwardedLambdas() {
        val result = compile("""
            import kzig.*
            @CExport fun run(x: Int): Int = arena {
                val values = intArrayOf(x, 2)
                val a = values.map { it + 1 }
                val b = values.fold(0) { total, next -> total + next }
                a[0] + b + values.elementAt(1)
            }
        """.trimIndent(), profile = Profile(sdk = Sdk.CORE, gc = false))
        assertTrue(result.success, result.diagnostics.toString())
        val sdk = result.dumps.getValue("sdk")
        for (name in listOf("map", "mapTo", "fold", "elementAt")) assertContains(sdk,"kotlin.collections.$name")
        assertFalse("LongArray" in sdk)
        assertFalse("local-gc" in result.dumps.getValue("capabilities"))
        assertFalse("kzt_GC =" in result.outputs.first().content)
    }

    @Test fun actualMustMatchAndApplicationCacheIncludesTheLibrary() {
        val source = root.resolve("SDK with spaces")
        val common = source.resolve("common").createDirectories().resolve("Expected.kt")
        val actual = source.resolve("actual").createDirectories().resolve("Actual.kt")
        val lib = root.resolve("my core.klib")
        common.writeText("package kotlin\npublic expect fun Int.countOneBits(): Int")
        val absent = assertFailsWith<CompilationError> { compiler.compileStdlib(source, lib) }
        assertEquals(Stage.STDLIB,absent.diagnostic.stage)
        assertFalse(lib.exists())
        actual.writeText("package kotlin\npublic actual fun Int.countOneBits(): Int = 17")
        compiler.compileStdlib(source, lib)
        val first = compile(count, klib = lib, cache = true)
        assertTrue(first.success,first.diagnostics.toString())
        assertContains(first.outputs.first().content, "@as(i32, 17)")
        val same = compile(count, klib = lib, cache = true)
        assertTrue(same.cacheEvents.any { "hit:" in it },same.cacheEvents.toString())
        assertEquals(first.outputs,same.outputs)
        val saved = lib.readBytes()
        actual.writeText("package kotlin\npublic actual fun Int.countOneBits(): Long = 17L")
        val mismatch = assertFailsWith<CompilationError> { compiler.compileStdlib(source, lib) }
        assertEquals("actual/Actual.kt",mismatch.diagnostic.location?.path)
        assertContentEquals(saved,lib.readBytes())
        actual.writeText("package kotlin\npublic actual fun Int.countOneBits(): Int = 42")
        compiler.compileStdlib(source, lib)
        val next = compile(count, klib = lib, cache = true)
        assertTrue(next.success,next.diagnostics.toString())
        assertContains(next.outputs.first().content,"@as(i32, 42)")
        assertFalse(next.cacheEvents.any { "hit:" in it })
        assertNotEquals(first.outputs.last(), next.outputs.last())
        lib.writeText("not a library")
        val bad = compile(count, klib = lib)
        assertTrue(bad.outputs.isEmpty())
        assertEquals(Stage.STDLIB, bad.diagnostics.single().stage)
    }

    @Test fun strictAllocatorIsSuppliedByTheRegionAndDoesNotLeakToTheEntry() {
        val source = """
            import kzig.*
            private fun make(n: Int): IntArray = intArrayOf(n, 2, 3).copyOf()
            private fun sum(n: Int): Int = make(n).sum()
            private fun runIsolated(n: Int): Int = arena(strict=true, capacity=4096) { sum(n) }
            @CExport fun run(n: Int): Int = runIsolated(n)
        """.trimIndent()
        val result = compile(source, profile=Profile(sdk=Sdk.CORE,target="aarch64-freestanding",gc=false,threads=false))
        assertTrue(result.success, result.diagnostics.toString())
        val code = result.outputs.first().content
        assertContains(code, "FixedBufferAllocator.init")
        assertFalse("ArenaAllocator.init(kzt_backing())" in code)
        assertFalse("kzt_GC =" in code)
        assertContains(code, "kzt_ctx: kzt_std.mem.Allocator")
        val external = compile(source.replace("runIsolated(n)", "runIsolated(n) + sum(n)"),
            profile=Profile(sdk=Sdk.CORE, gc=false))
        assertTrue(external.diagnostics.any { "--no-gc" in it.message }, external.diagnostics.toString())
    }

    @Test fun explicitNoneDoesNotFallBackToTheOldPipelineIntrinsics() {
        for (text in listOf("fun f(a:IntArray) = a.sum()", "fun f(a:Int) = a.let { it + 1 }")) {
            assertContains(compile(text, Sdk.NONE).diagnostics.first { it.severity == Severity.ERROR }.message, "--sdk=none")
            assertTrue(compile(text).success)
        }
        val direct = compile("fun f(a:IntArray):Int { var n=0; for(i in 0 until a.size) n+=a[i]; return n }", Sdk.NONE)
        assertTrue(direct.success,direct.diagnostics.toString())
    }

    @Test fun sdkEffectsStillProtectArenaBoundaries() {
        for ((body, message) in listOf(
            "val a=intArrayOf(n); return arena { a.fill(1); a[0] }" to "cannot write external storage",
            "val a=intArrayOf(n); return arena(strict=true) { a.sum() }" to "strict arena",
            "return arena { throw IllegalArgumentException(\"user=\$n\") }" to "exception contains arena storage",
            "return arena { val s=\"bad=\$n\"; throw IllegalStateException(s) }" to "exception contains arena storage",
        )) {
            val result = compile("import kzig.*\n@CExport fun test(n:Int):Int { $body }")
            assertTrue(result.diagnostics.any { message in it.message }, "$body -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
    }

    @Test fun invalidLibraryHooksAndWritableStaticDataAreRejected() {
        val source = root.resolve("invalid")
        source.resolve("common").createDirectories()
        val actual = source.resolve("actual").createDirectories().resolve("Hooks.kt")
        val output = root.resolve("invalid.klib")
        for (declaration in listOf(
            "internal external fun kzMissing(value: Int): Int",
            "internal external fun kzPop32(value: Long): Int",
            "public external fun kzPop32(value: Int): Int",
            "private var values = intArrayOf(1, 2)",
            "private val values = intArrayOf(value())",
        )) {
            actual.writeText("package kotlin\nfun value() = 1\n$declaration")
            val rejected = assertFailsWith<CompilationError> { compiler.compileStdlib(source, output) }
            assertEquals(Stage.STDLIB, rejected.diagnostic.stage, declaration)
            assertFalse(output.exists())
        }
        actual.writeText("package kotlin\nprivate val table = intArrayOf(1,2)\n" +
            "public fun Int.change(): Int { table[0] = this; return table[0] }")
        compiler.compileStdlib(source,output)
        val write = compile("fun app() = 42.change()", klib=output)
        assertTrue(write.diagnostics.any { "read-only" in it.message }, write.diagnostics.toString())
    }

    @Test fun internalUnsignedBridgeIsNotAnApplicationDependency() {
        val valid = compile("import kzig.*\n@CExport fun quotient(a: ULong, b: ULong): ULong = a / b")
        assertTrue(valid.success, valid.diagnostics.toString())
        assertContains(valid.dumps.getValue("sdk"), "upstream-actual kotlin.ulongDivide")
        assertFalse(compile("fun app(): UInt = kotlin.uintDivide(42u, 2u)").success)
    }

    @Test fun noSdkSymbolsInUnrelatedModules() {
        val source="import kzig.*\n@CExport fun add(a: Int, b: Int) = a + b"
        val normal=compile(source)
        val bare=compile(source, Sdk.NONE)
        assertTrue(normal.success && bare.success)
        assertEquals(normal.outputs.first(),bare.outputs.first())
        assertContains(normal.dumps.getValue("sdk"),"selected=0")
        assertFalse(compile(source,profile=Profile(stdlib=false,sdk=Sdk.CORE)).success)
    }
}
