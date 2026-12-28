package org.kzig.driver

import org.kzig.core.*
import java.io.File
import kotlin.test.*

class ModulesTest {
    private val compiler = Compiler()
    private val lib = SourceInput("math/Lib.kt", """
        package math
        internal fun twice(x: Int) = x * 2
        fun sum(x: Int) = twice(x) + x
    """.trimIndent(), "math")
    private val deps = mapOf("main" to setOf("math"))

    private fun app(target: String) = SourceInput("Main.kt", """
        import kzig.CExport
        @CExport fun test(x: Int) = math.$target(x)
    """.trimIndent())

    @Test fun dependencyVisibility() {
        val accepted = compiler.compile(CompilationRequest(listOf(lib, app("sum")), dependencies = deps))
        assertTrue(accepted.success, accepted.diagnostics.toString())
        assertContains(accepted.outputs.single().content, "kz_math_sum__i")
        val rejected = compiler.compile(CompilationRequest(listOf(app("twice"), lib), dependencies = deps))
        val error = rejected.diagnostics.single { it.severity == Severity.ERROR }
        assertEquals(2, error.location?.start?.line)
        assertEquals("Main.kt", error.location?.path)
        assertEquals("math", error.related.single().module)
        assertContains(error.message, "internal")
        assertContains(error.message, "math")
        val missing = compiler.compile(CompilationRequest(listOf(lib, app("sum"))))
        assertContains(missing.diagnostics.last().message, "missing source dependency")
        val cycle = compiler.compile(CompilationRequest(listOf(lib, app("sum")), dependencies = deps + ("math" to setOf("main"))))
        assertContains(cycle.diagnostics.single().message, "cyclic")
    }

    @Test fun sortedOverloadsAndKeywords() {
        val a = SourceInput("a/Lib.kt", "package a\nfun plus(x: Int) = x - 1\nfun plus(x: Boolean) = if (x) 1 else 2")
        val b = SourceInput("b/Lib.kt", "package b\nfun plus(x: Int) = x + 1")
        val main = SourceInput("Main.kt", """
            import kzig.CExport
            @CExport fun test(fn: Int) = a.plus(fn) + a.plus(true) + b.plus(fn)
        """.trimIndent())
        val files = listOf(main, a, b)
        val result = compiler.compile(CompilationRequest(files))
        assertTrue(result.success, result.diagnostics.toString())
        assertEquals(result.outputs, compiler.compile(CompilationRequest(files.reversed())).outputs)
        val zig = result.outputs.single().content
        listOf("kz_a_plus__i", "kz_a_plus__b", "kz_b_plus__i", "@\"test\"", "@\"fn\"").forEach {
            assertContains(zig, it)
        }
    }

    @Test fun controlFlowAndReceiverOrder() {
        val flow = File(System.getProperty("kzig.testData"), "inputs/Flow.kt").readText()
        val result = compiler.compile(CompilationRequest(listOf(SourceInput("Flow.kt", flow))))
        assertTrue(result.success, result.diagnostics.toString())
        val zig = result.outputs.single().content
        assertEquals(7, Regex("""\btick\(""").findAll(zig.substringBefore("export fn range_sum")).count())
        assertContains(zig, "while (")
        assertContains(zig, "i64")
        assertFalse("_ = v_unary;" in zig)
    }

    @Test fun checksConstantsBeforeFolding() {
        val main = SourceInput("app/Main.kt", "fun run() = lib.answer + 1")
        val lib = SourceInput("lib/Const.kt", "package lib\ninternal const val answer = 41", "lib")
        val request = CompilationRequest(listOf(main, lib), dependencies = mapOf("main" to setOf("lib")))
        val hidden = compiler.compile(request)
        val error = hidden.diagnostics.single { it.severity == Severity.ERROR }
        assertEquals(Stage.FIR, error.stage)
        assertContains(error.message, "internal")
        assertEquals("app/Main.kt", error.location?.path)
        assertEquals("lib/Const.kt", error.related.single().path)
        val visible = lib.copy(content = lib.content.replace("internal", "public"))
        val valid = compiler.compile(request.copy(sources = listOf(main, visible)))
        assertTrue(valid.success, valid.diagnostics.toString())
        val missing = compiler.compile(request.copy(sources = listOf(main, visible), dependencies = emptyMap()))
        assertTrue(missing.diagnostics.any { "missing source dependency" in it.message })
    }

    @Test fun checksInternalConstructorsAndPropertiesIncludingRefAccess() {
        val library = SourceInput("Lib.kt", """
            package lib
            class Box internal constructor(internal var item: Int)
            fun create() = Box(1)
        """.trimIndent(), "lib")
        for (call in listOf(
            "fun bad() = Box(2)",
            "fun bad() = create().item",
            "fun bad() { create().item = 42 }",
            "fun bad(x: Ref<Box>) = x.item",
        )) {
            val main = SourceInput("Main.kt", "import lib.*\nimport kzig.Ref\n$call")
            val result = compiler.compile(CompilationRequest(listOf(main, library), dependencies = mapOf("main" to setOf("lib"))))
            assertTrue(result.diagnostics.any { it.location?.path == "Main.kt" && "internal" in it.message },
                "$call -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
    }

    @Test fun cAbiUsesUniqueParametersAndReservedSymbolsAreRejected() {
        val options = CompilerOptions(emitHeader = true)
        fun compile(body: String) = compiler.compile(CompilationRequest(
            listOf(SourceInput("Main.kt", "import kzig.CExport\n@CExport $body")), options))
        val valid = compile("fun sum(`int`: Int, arg0: Int) = `int` + arg0")
        assertTrue(valid.success, valid.diagnostics.toString())
        assertContains(valid.outputs.last().content, "int32_t sum(int32_t arg0, int32_t arg1);")
        for (name in listOf("bool", "kzig_last_error", "kzt_app_main", "int32_t")) {
            val result = compile("fun $name(n: Int) = n + 1")
            assertFalse(result.success, name)
            assertTrue(result.outputs.isEmpty())
        }
    }

    @Test fun rejectsJvmPlatformCalls() {
        val result = compiler.compile(CompilationRequest(listOf(SourceInput("Platform.kt",
            "fun abs(x: Int) = java.lang.Math.abs(x)"))))
        val error = result.diagnostics.single { it.severity == Severity.ERROR }
        assertContains(error.message, "JVM API")
        assertEquals("Platform.kt", error.location?.path)
        assertTrue(result.outputs.isEmpty())
    }
}
