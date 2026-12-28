package org.kzig.driver

import org.kzig.core.*
import java.io.File
import kotlin.test.*

class ArenasTest {
    private val compiler = Compiler()
    private fun compile(text: String): CompilationResult {
        val header = """
            import kzig.*
            class Node(var n: Int)
            class Box(var child: Node)
            data class Wrap(val node: Node)
            fun link(b: Box, n: Node) { b.child = n }
            fun fresh(x: Int) = Node(x)
            external fun opaque(x: Int): Int
            fun externalCall(x: Int) = opaque(x)
        """.trimIndent()
        return compiler.compile(CompilationRequest(listOf(SourceInput("Arena.kt", "$header\n$text"))))
    }

    private fun reject(vararg inputs: Pair<String, String>) {
        for ((code, reason) in inputs) {
            val result = compile(code)
            assertFalse(result.success, "unexpected success: $code")
            assertTrue(result.outputs.isEmpty())
            val error = result.diagnostics.firstOrNull { reason in it.message && it.location?.path == "Arena.kt" }
            assertNotNull(error, "$code -> ${result.diagnostics}")
            if ("unsafe arena call" in reason) assertTrue(error.related.isNotEmpty())
        }
    }

    @Test fun safeRegions() {
        val input = File(System.getProperty("kzig.testData"), "inputs/Arenas.kt").readText()
        val result = compiler.compile(CompilationRequest(listOf(SourceInput("Arenas.kt", input))))
        assertTrue(result.success, result.diagnostics.toString())
        val zig = result.outputs.single().content
        assertContains(zig, "FixedBufferAllocator.init")
        assertContains(zig, "defer kzt_trace(2);")
        assertContains(zig, "kzt_manualFree(i32,")
        val external = compile("""
            @Isolated external fun safe(x: Int): Int
            fun compute(a: Int) = arena(strict = true) { safe(a) }
            fun borrow(n: Node) = arena { n.n }
        """.trimIndent())
        assertTrue(external.success, external.diagnostics.toString())
    }

    @Test fun escapeAndSavePaths() = reject(
        "fun f() = arena { Node(1) }" to "escapes through result",
        "fun f() = arena { fresh(1) }" to "escapes through result",
        "fun f() = arena { Wrap(Node(1)) }" to "escapes through result",
        "fun f() = arena { var x = 1; Ref(x) }" to "escapes through result",
        "fun f(b: Box) = arena { link(b, Node(1)) }" to "cannot write external",
        "fun f(n: Node) = arena { n.n++ }" to "cannot write external",
        "fun f(a: ByteArray) = arena { a[0] = 2 }" to "cannot write external",
        "fun f(x: ArrayList<Node>) = arena { x.add(Node(1)) }" to "cannot write external",
        "fun f() = arena { val a = arrayOf(Node(1)); LocalMemory { a.copyOf() } }" to "escapes through a store",
        "fun f() = arena { arena { Node(2) } }" to "escapes through result",
        "fun f() = arena { externalCall(1) }" to "unsafe arena call",
        "fun f(n: Node) = GlobalMemory { Box(n) }" to "shared object cannot retain",
    )

    @Test fun isolationAndManualMemory() = reject(
        "fun f(r: Ref<Int>) = arena(strict = true) { r.value }" to "strict arena cannot access",
        "fun f(n: Node) = arena(strict = true) { n.n }" to "strict arena cannot access",
        "fun f() = arena(strict = true) { GlobalMemory { 42 } }" to "non-isolated",
        "fun f() = arena(strict = true) { externalCall(1) }" to "unsafe arena call",
        "fun f() = arena(strict = true) { SelfHostMemory.alloc(1) }" to "prepared self-hosted",
        "fun f() = SelfHostMemory.alloc(Wrap(Node(1)))" to "without managed references",
        "fun f() { val a = SelfHostMemory.alloc(1); val b = a; SelfHostMemory.free(a); SelfHostMemory.free(b) }" to "explicit release",
        "fun f(p: Long) = SelfHostMemory.free(SelfHostMemory.attach<Int>(p))" to "cannot free an attached",
        "fun f() { val x = SelfHostMemory.alloc(1); arena { x.value = 0 } }" to "cannot write external",
    )

    @Test fun exceptionPayloadCannotEscape() = reject(
        "fun f(n: Int): Int = arena { throw IllegalArgumentException(\"number=\$n\") }" to "exception contains arena storage",
        "fun fail(s: String) { throw RuntimeException(s) }\n" +
            "fun f(n: Int) = arena { fail(\"value=\$n\") }" to "exception contains arena storage",
        "fun fail(n: Int) { throw RuntimeException(\"number=\$n\") }\n" +
            "fun forward(n: Int) = fail(n)\nfun f(n: Int) = arena { forward(n) }" to "exception contains arena storage",
        "fun f(n: Int) = arena { IllegalArgumentException(\"value=\$n\") }" to "escapes through result",
    )

    @Test fun completionMustCopy() = reject(
        "fun f() = arena { ArenaComplete(Node(1)) }" to "consumed immediately",
        "fun f() = arena { ArenaComplete(Node(1)) }.complete { it }" to "escapes through complete",
        "fun f() = arena { ArenaComplete(Node(1)) }.complete { Wrap(it) }" to "escapes through complete",
        "fun f() = arena { ArenaComplete(Node(1)) }.complete { it.n++; it.n }" to "read-only",
    )
}
