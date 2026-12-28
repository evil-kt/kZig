package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class SnapshotTest {
    private val compiler = Compiler()
    private val header = """
        import kzig.*
        class Node(var x: Int, var link: Node? = null)
        data class Pairing(val a: Node, val b: Node)
    """.trimIndent()

    private fun compile(code: String) = compiler.compile(CompilationRequest(
        listOf(SourceInput("Case.kt", "$header\n$code")), CompilerOptions(dumpCapabilities = true),
    ))

    @Test fun ownedCopiesAreIsolatedFromOuterAliases() {
        val result = compile("""
            fun f(x: Node) = arena(input = Pairing(x, x)) { p ->
                p.a.x++
                p.b.x
            }
        """.trimIndent())
        assertTrue(result.success, result.diagnostics.toString())
        assertContains(result.dumps.getValue("capabilities"), "snapshot")
        val output = result.outputs.single().content
        assertTrue(output.indexOf("kzt_Snapshot.copy(") < output.indexOf("kzt_trace(3);"))
        assertEquals(1, output.lines().count { it.startsWith("fn kzt_fill_") })
        val scalar = compile("fun f(x: Int) = arena(input = x) { it + 1 }")
        assertTrue(scalar.success, scalar.diagnostics.toString())
        assertFalse("kzt_Snapshot" in scalar.outputs.single().content)
    }

    @Test fun namedArgumentReorderingKeepsImmediateCompletion() {
        val result = compile("""
            external fun input(): Int
            fun run(): Int = arena(input = Node(input()), capacity = 1024) { copied ->
                ArenaComplete(copied)
            }.complete { it.x }
        """.trimIndent())
        assertTrue(result.success, result.diagnostics.toString())
        val lines = result.outputs.single().content.lines()
        assertEquals(1, lines.count { "input()" in it && "extern fn" !in it })
        assertTrue(lines.indexOfFirst { "input()" in it && "extern fn" !in it } < lines.indexOfFirst { "kzt_trace(3)" in it })
    }

    @Test fun rejectIncompleteOrEscapingCopies() {
        for ((code, reason) in listOf(
            "fun f(x: Node) = arena(input = x) { x.x }" to "external managed",
            "fun f(x: Node) = arena(input = x) { it }" to "escapes through result",
            "fun f(x: Node) = arena(input = x) { Ref(it.x) }" to "escapes through result",
            "fun f(x: Node) = arena(input = x) { ArenaComplete(it) }.complete { it }" to "escapes through complete",
            "data class Wrapped(val r: Ref<Int>)\nfun f(x: Wrapped) = arena(input = x) { it.r.value }" to "snapshot input.r",
            "fun f(x: List<Int>) = arena(input = x) { it.size }" to "cannot snapshot",
            "fun f(x: Any) = arena(input = x) { 42 }" to "cannot snapshot",
            "fun f() = arena(strict = true) { val x = Node(1); arena(input = x) { it.x } }" to "prepare an object snapshot",
            "fun f(x: Node) = arena(input = x) { LocalGC.collect() }" to "cannot request GC",
        )) {
            val result = compile(code)
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { reason in it.message && it.location != null },
                "$code -> ${result.diagnostics}")
        }
    }
}
