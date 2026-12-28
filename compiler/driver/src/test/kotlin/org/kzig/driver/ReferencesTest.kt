package org.kzig.driver

import org.kzig.core.*
import java.io.File
import kotlin.test.*

class ReferencesTest {
    private val compiler = Compiler()
    private fun compile(text: String): CompilationResult {
        val header = """
            package tests
            import kzig.*
            data class P(var x: Int) { fun move(n: Int) { x += n } }
        """.trimIndent()
        return compiler.compile(CompilationRequest(
            listOf(SourceInput("Test.kt", "$header\n$text")), CompilerOptions(dumpAnalysis = true),
        ))
    }

    @Test fun refLookupWithExplicitImport() {
        val source = SourceInput("Import.kt", """
            package test
            import kzig.Ref
            data class Box(var x: Int) { fun move(n: Int) { x += n } }
            fun test(): Int {
                var box = Box(40)
                val ref = Ref(box)
                ref.x++
                ref.move(1)
                return box.x
            }
        """.trimIndent())
        val result = compiler.compile(CompilationRequest(listOf(source)))
        assertTrue(result.success, result.diagnostics.toString())
    }

    @Test fun fixedStorageAndEscapingBorrow() {
        val input = File(System.getProperty("kzig.testData"), "inputs/Refs.kt").readText()
        val result = compiler.compile(CompilationRequest(listOf(SourceInput("Refs.kt", input)),
            CompilerOptions(dumpFir = true, dumpAnalysis = true)))
        assertTrue(result.success, result.diagnostics.toString())
        val source = result.outputs.single().content
        assertContains(source, "const local = (kzt_new(")
        assertContains(source, "kzt_Ref.direct(&(p))")
        assertContains(source, "kzt_Ref.init(kzt_ctx,")
        assertContains(result.dumps.getValue("analysis"), "caller-storage=[local]")
        assertContains(result.dumps.getValue("analysis"), "kz_refs_read__r: NONE read=[0] write=[]")
        assertContains(result.dumps.getValue("analysis"), "kz_refs_add__ri: NONE read=[0] write=[0]")
    }

    @Test fun rejectsUnstableOrReadOnlyAliases() {
        for (code in listOf(
            "fun f() { Ref(P(1)) }",
            "fun f(items: ArrayList<P>) { Ref(items[0]) }",
            "fun f() { val p = P(1); val a = Ref(p); val b = a; b.x++ }",
            "fun f(r: ReadOnlyRef<P>) { r.x = 3 }",
            "fun f(r: ReadOnlyRef<P>) { r.value.x = 3 }",
            "fun f(r: ReadOnlyRef<P>) { r.move(2) }",
            "fun f(r: ReadOnlyRef<P>) { (r as Ref<P>).x = 3 }",
            "fun f(r: ReadOnlyRef<P>): Any = r",
            "fun f(r: ReadOnlyRef<P>) { r.access { it.x++ } }",
            "fun f() { val p = P(1); p.move(3) }",
            "fun write(r: Ref<P>) { r.x = 3 }\nfun f() { val p = P(1); write(Ref(p)) }",
        )) {
            val result = compile(code)
            assertTrue(result.diagnostics.any { it.severity == Severity.ERROR && it.location?.path == "Test.kt" },
                "$code -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty(), code)
        }
    }

    @Test fun witnessHasStableSourceSitesThroughARecursiveCycle() {
        val text = """
            package trace
            import kzig.CExport
            external fun save(n: Int): Int
            fun a(n: Int): Int = if (n > 0) b(n - 1) else save(n)
            fun b(n: Int): Int = a(n)
            @CExport fun test(n: Int): Int = b(n)
        """.trimIndent()
        val options = CompilerOptions(dumpAnalysis = true, emitIndex = true)
        val result = compiler.compile(CompilationRequest(listOf(SourceInput("Trace.kt", text)), options))
        assertTrue(result.success, result.diagnostics.toString())
        val path = result.dumps.getValue("analysis").lines().single { it.startsWith("  via trace.test ") }
        for (marker in listOf("trace.test (Trace.kt:6:", "trace.b (Trace.kt:5:", "trace.a (Trace.kt:4:",
            "trace.save (Trace.kt:3:", "unverified external call")) assertContains(path, marker)
        val index = result.outputs.last().content
        assertContains(index, "\"escapePath\"")
        assertContains(index, "trace.save")
        assertFalse("kzig-src-" in path)
    }

    @Test fun interproceduralAndRecursiveSummaries() {
        val result = compile("""
            class Child(var n: Int)
            class Parent(var child: Child)
            fun link(parent: Parent, child: Child) { parent.child = child }
            fun forward(parent: Parent, child: Child, n: Int) {
                if (n > 0) recurse(parent, child, n - 1) else link(parent, child)
            }
            fun recurse(parent: Parent, child: Child, n: Int) { forward(parent, child, n) }
            external fun opaque(x: Int): Int
            fun unknown(n: Int) = opaque(n)
        """.trimIndent())
        assertTrue(result.success, result.diagnostics.toString())
        val analysis = result.dumps.getValue("analysis")
        for (name in listOf("link", "forward", "recurse")) {
            val line = analysis.lines().single { "_${name}__" in it }
            assertContains(line, "NONE")
            assertContains(line, "write=[0]")
            assertContains(line, "store=[1->0]")
        }
        val external = analysis.lines().single { "_unknown__" in it }
        assertContains(external, "READ_WRITE")
        assertContains(external, "suspend=true unknown=true")
    }
}
