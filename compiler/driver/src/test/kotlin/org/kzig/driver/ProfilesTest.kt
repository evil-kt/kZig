package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class ProfilesTest {
    private val compiler = Compiler()

    private fun compile(text: String, profile: Profile): CompilationResult =
        compiler.compile(CompilationRequest(
            listOf(SourceInput("Profile.kt", "import kzig.*\n$text")),
            CompilerOptions(profile = profile, dumpCapabilities = true),
        ))

    @Test fun scalarOnlyAndDeadLibraryCode() {
        val source = """
            class Node(val n: Int)
            fun cold() = Node(99)
            @CExport fun add(x: Int) = x + 1
        """.trimIndent()
        val minimal = compile(source, Profile(stdlib = false, gc = false, runtime = false, exceptions = false, threads = false))
        assertTrue(minimal.success, minimal.diagnostics.toString())
        assertContains(minimal.dumps.getValue("capabilities"), "runtime=none")
        val zig = minimal.outputs.single().content
        for (pattern in listOf("kzt_std", "kzt_heap", "kzt_ctx", "cold", "threadlocal")) assertFalse(pattern in zig)
    }

    @Test fun axesCannotBypassTargetCapabilityRestrictions() {
        for (profile in listOf(
            Profile(targetOS = "UEFI", targetArch = "amd64", targetLib = "none"),
            Profile(target = "freestanding-armv8a-none"),
            Profile(targetOS = "uefi"),
        )) {
            val main = compile("fun main() = 0", profile)
            assertEquals(Stage.IR, main.diagnostics.single().stage)
            assertContains(main.diagnostics.single().message, "target ${profile.resolvedTarget.name}")
            assertTrue(main.outputs.isEmpty())
            val simple = compile("@CExport fun compute(x: Int) = x + 1", profile)
            assertTrue(simple.success, simple.diagnostics.toString())
            assertContains(simple.outputs.single().content, "link_libc")
        }
    }

    @Test fun invalidTargetDoesNotReachKotlinOrPublishOutput() {
        for (profile in listOf(
            Profile(target = "linux-aarch64-glibc", targetLib = "musl"),
            Profile(targetOS = "UEFI", targetLib = "msvc"),
            Profile(targetArch = "unknown"),
        )) {
            val result = compile("invalid syntax", profile)
            assertEquals(Stage.INPUT, result.diagnostics.single().stage)
            assertTrue(result.outputs.isEmpty())
            assertTrue(result.cacheEvents.isEmpty())
        }
    }

    @Test fun processInputsUseTheHostedAdapterOnly() {
        val program = "fun main(args: Array<String>) = args.size"
        val args = compile(program, Profile(gc = false, threads = false))
        assertTrue(args.success, args.diagnostics.toString())
        assertContains(args.dumps.getValue("capabilities"), "process-arguments")
        assertFalse("const kzt_GC" in args.outputs.first().content)
        assertFalse("kzt_arguments(" in compile("fun main() = 0", Profile()).outputs.first().content)
        for ((code, profile, reason) in listOf(
            Triple(program, Profile(stdlib = false), "--nostd"),
            Triple(program, Profile(target = "aarch64-uefi"), "target aarch64-uefi"),
            Triple("fun main(n: Int) = n", Profile(), "Array<String>"),
            Triple("fun main(a: Array<Int>) = 0", Profile(), "Array<String>"),
            Triple("@CExport fun wrong(a: Array<String>) = a.size", Profile(), "C-compatible type"),
        )) {
            val invalid = compile(code, profile)
            assertTrue(invalid.diagnostics.any { reason in it.message }, "$code ${invalid.diagnostics}")
            assertTrue(invalid.outputs.isEmpty())
        }
    }

    @Test fun allocationContextMatters() {
        val helper = "class Obj(val n: Int)\nfun make(x: Int) = Obj(x)\n"
        val profile = Profile(gc = false, stdlib = false, threads = false)
        val arena = compile(helper + "@CExport fun run(x: Int) = arena { make(x).n }", profile)
        assertTrue(arena.success, arena.diagnostics.toString())
        assertContains(arena.dumps.getValue("capabilities"), "arena")
        assertFalse("local-gc" in arena.dumps.getValue("capabilities"))
        assertFalse("threadlocal" in arena.outputs.single().content)
        val ordinary = compile(helper + "@CExport fun run(x: Int) = make(x).n", profile)
        val reason = ordinary.diagnostics.single { it.severity == Severity.ERROR }.message
        assertContains(reason, "--no-gc")
        assertContains(reason, "run -> kz_make")
        assertContains(reason, "new Obj")
    }

    @Test fun traceMetadataIsOptionalAndSeparateFromTheScalarAbi() {
        val input = "@CExport fun divide(n: Int) = 42 / n"
        val standard = compile(input, Profile())
        val debug = compile(input, Profile(stackTraces = true, threads = false))
        assertTrue(standard.success, standard.diagnostics.toString())
        assertTrue(debug.success, debug.diagnostics.toString())
        assertFalse("kzig_trace_line" in standard.outputs.single().content)
        assertContains(debug.outputs.single().content, "kzig_trace_line")
        assertContains(debug.dumps.getValue("capabilities"), "stack-traces")
        assertFalse("threadlocal var" in debug.outputs.single().content)
        val pure = compile("@CExport fun answer() = 42", Profile(runtime = false, stackTraces = true))
        assertTrue(pure.success)
        assertFalse("kzt_Trace" in pure.outputs.single().content)
    }

    @Test fun processInputDoesNotEnterATightRegion() {
        for (program in listOf(
            "fun main() { arena { readlnOrNull() } }",
            "fun read() = readln()\nfun main() { arena(strict = true) { read().length } }",
            "fun f() = readln()",
        )) {
            val result = compile(program, Profile())
            assertTrue(result.diagnostics.any { it.severity == Severity.ERROR && it.location != null },
                "$program -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
    }

    @Test fun disabledFeaturesReportPath() {
        val checks = listOf(
            Triple("@CExport fun test(n: Int) = n / 2", Profile(exceptions = false), "--no-exceptions"),
            Triple("@CExport fun test() = \"abc\".length", Profile(stdlib = false), "--nostd"),
            Triple("@CExport fun test() = arena { 2 }", Profile(runtime = false), "--no-runtime"),
            Triple("@CExport fun test() = GlobalMemory { 2 }", Profile(threads = false), "--single-threaded"),
            Triple("@CExport fun test(n: Int): Int { val x: Any = n; return x as Int }", Profile(gc = false), "--no-gc"),
        )
        for ((source, profile, reason) in checks) {
            val result = compile(source, profile)
            assertTrue(result.diagnostics.any { reason in it.message && "test ->" in it.message },
                "$source ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
    }
}
