package org.kzig.driver

import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import java.io.File
import kotlin.test.*

class RecordsTest {
    @TempDir lateinit var cache: File
    private val compiler = Compiler()
    private val options = CompilerOptions(dumpLayout = true, emitHeader = true)

    private fun compile(text: String, config: CompilerOptions = options) =
        compiler.compile(CompilationRequest(listOf(SourceInput("Test.kt", "import kzig.*\n$text")), config))

    @Test fun recordIdentityAndScanning() {
        val input = File(System.getProperty("kzig.testData"), "inputs/Records.kt").readText()
        val result = compiler.compile(CompilationRequest(listOf(SourceInput("Records.kt", input)), options))
        assertTrue(result.success, result.diagnostics.toString())
        val layout = result.dumps.getValue("layout")
        assertContains(layout, "records.Player identity")
        assertContains(layout, "records.Counter identity")
        assertContains(layout, "records.Vector value")
        assertContains(layout, "records.Event value adaptive size=16 align=8 fields=[player@0, position@8] scan=[0]")
        assertContains(layout, "records.Message value adaptive size=24 align=8 fields=[number@16, event@0] scan=[0]")
        assertContains(layout, "records.Reordered value adaptive size=8 align=4 fields=[a@4, b@0, c@5] scan=[]")
        val header = result.outputs.single { it.name.endsWith(".h") }.content
        assertContains(header, "K_records_A a;")
        assertFalse("Player" in header)
        assertFalse("kzt_ctx" in header)
    }

    @Test fun writesAndIdentityAreChecked() {
        val p = "data class P(var x: Int)\n"
        for ((code, reason) in listOf(
            p + "fun test() { val p = P(1); p.x++ }" to "cannot mutate value in val",
            p + "data class V(val p: P)\nfun test() { var v = V(P(1)); v.p.x = 2 }" to "cannot write through val field",
            p + "fun test(a: P, b: P) = a === b" to "has no reference identity",
            "@IdentityClass class X(val i: Int)" to "@IdentityClass",
            "@CStruct data class Foo(val bar: Bar)\nclass Bar(val x: Int)" to "Foo.bar -> Bar",
            "data class A(val b: B)\ndata class B(val a: A)" to "A.b -> B.a -> A",
            p + "@CExport fun leak(p: P) = p" to "@CStruct layout",
        )) {
            val result = compile(code)
            assertFalse(result.success, code)
            assertTrue(result.diagnostics.any { it.location?.path == "Test.kt" && reason in it.message },
                "$code -> ${result.diagnostics}")
        }
    }

    @Test fun sameLibraryDifferentFinalLayout() {
        val base = SourceInput("model/A.kt", "package model\ndata class A(val kind: Byte, val id: Int, val flags: Byte)", "model")
        val options = options.copy(cacheDirectory = cache.absolutePath)
        fun build(withB: Boolean, defaultC: Boolean = false): CompilationResult {
            val b = if (withB) "@CStruct data class B(val a: A)" else ""
            val app = SourceInput("Main.kt", "import model.A\nimport kzig.CStruct\n$b\ndata class C(val a: A, val count: Int)\nfun id(a: A) = a.id")
            val result = compiler.compile(CompilationRequest(listOf(base, app), options.copy(defaultCStruct = defaultC),
                mapOf("main" to setOf("model"))))
            assertTrue(result.success, result.diagnostics.toString())
            return result
        }
        val before = build(false)
        assertContains(before.dumps.getValue("layout"), "model.A value adaptive size=8 align=4 fields=[kind@4, id@0, flags@5]")
        val after = build(true)
        assertTrue(after.cacheEvents.any { it == "reuse: src_model" }, after.cacheEvents.toString())
        val layout = after.dumps.getValue("layout")
        assertContains(layout, "model.A value C (@CStruct B.a -> model.A) size=12 align=4 fields=[kind@0, id@4, flags@8]")
        assertContains(layout, "C value adaptive")
        assertEquals(1, layout.lines().count { it.startsWith("model.A ") })
        val forced = build(false, defaultC = true)
        assertContains(forced.dumps.getValue("layout"), "model.A value C (DefaultCStruct model.A) size=12")
        val again = build(false)
        assertTrue(again.cacheEvents.any { it.startsWith("hit:") }, again.cacheEvents.toString())
        assertEquals(before.outputs, again.outputs)
        assertEquals(before.dumps, again.dumps)
    }
}
