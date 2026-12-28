package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class PermissionFlowTest {
    private val compiler = Compiler()
    private val prelude = """
        import kzig.*
        class Node(var x: Int) { fun move() { x++ } }
        data class Box(val node: Node, val data: IntArray)
        class Holder(val child: Node)
        fun pass(n: Node) = n
        fun chain(n: Node) = pass(n)
        fun wrap(n: Node) = Holder(n)
        fun update(n: Node) { n.x = 77 }
        fun keep(a: IntArray) = a
    """.trimIndent()
    private fun compile(code: String) = compiler.compile(CompilationRequest(
        listOf(SourceInput("Views.kt", "$prelude\n$code")),
    ))

    @Test fun authorityCannotBeRecoveredByReturningOrWrappingAnAlias() {
        val cases = listOf(
            "val x = pass(r.node); x.x = 7",
            "val x = chain(r.node); x.move()",
            "val x = wrap(r.node); x.child.x++",
            "val x = chain(r.node); update(x)",
            "val x = if (b) pass(r.node) else Node(0); x.x++",
            "val x = try { pass(r.node) } catch (e: Exception) { Node(2) }; x.x++",
            "val y = keep(r.data); y[0] = 4",
            "val z: Any = pass(r.node); (z as Node).x++",
            "val a = arrayOf(pass(r.node)); a[0].x++",
            "val h = Holder(pass(r.node)); h.child.move()",
            "val addr = Ref(chain(r.node).x); addr.value++",
        )
        for (snippet in cases) {
            val result = compile("fun f(r: ReadOnlyRef<Box>, b: Boolean) { $snippet }")
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { "read-only" in it.message && it.location != null },
                "$snippet -> ${result.diagnostics}")
        }
        val leak = compile("fun f(r: ReadOnlyRef<Box>): Node = chain(r.node)")
        assertTrue(leak.diagnostics.any { "read-only" in it.message })
    }

    @Test fun retainMutableOwnershipOfFreshCopiesAndPlainInputs() {
        val valid = compile("""
            fun copy(x: Node) = Node(x.x)
            fun f(r: ReadOnlyRef<Box>, writable: Node): Int {
                val owned = copy(r.node)
                val data = keep(r.data).copyOf()
                val alias = chain(writable)
                data[0] = owned.x
                owned.move()
                alias.x++
                return chain(r.node).x + owned.x + data[0] + alias.x
            }
        """.trimIndent())
        assertTrue(valid.success, valid.diagnostics.toString())
    }
}
