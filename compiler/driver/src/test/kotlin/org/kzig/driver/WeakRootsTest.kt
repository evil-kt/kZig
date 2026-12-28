package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class WeakRootsTest {
    private val compiler = Compiler()
    private fun compile(body: String, optIn: Boolean = true): CompilationResult {
        val marker = if (optIn) "@file:OptIn(kzig.ExperimentalWeakRoots::class)\n" else ""
        return compiler.compile(CompilationRequest(listOf(SourceInput("Weak.kt",
            marker + "import kzig.*\nclass Node(val x: Int)\n" + body)), CompilerOptions(dumpCapabilities = true)))
    }

    @Test fun optionalAndTyped() {
        val body = "fun track() = GlobalMemory.weak(GlobalMemory { Node(42) })"
        val enabled = compile(body)
        assertTrue(enabled.success, enabled.diagnostics.toString())
        assertContains(enabled.dumps.getValue("capabilities"), "weak-roots")
        assertContains(enabled.outputs.single().content, "pub const kzt_WeakSlots")
        val ordinary = compile("fun keep() = GlobalMemory.root(GlobalMemory { Node(42) })")
        assertTrue(ordinary.success)
        assertFalse("pub const kzt_WeakSlots" in ordinary.outputs.single().content)
        assertFalse("weak-roots" in ordinary.dumps.getValue("capabilities"))
        assertTrue(compile(body, false).diagnostics.any { it.stage == Stage.K2 && it.severity == Severity.ERROR })
    }

    @Test fun rejectPrivateTargetsAndChangesToRootsInsideRegions() {
        for ((body, reason) in listOf(
            "fun f() = GlobalMemory.weak(Node(42))" to "GlobalMemory allocation",
            "fun f() = GlobalMemory.openWeak<Int>(1)" to "identity class",
            "fun f() = arena { GlobalMemory.releaseWeak(1) }" to "arena cannot",
            "fun remove(t: Long) = GlobalMemory.releaseWeak(t)\nfun f() = arena { remove(1) }" to "unsafe arena call",
            "fun f() = arena(strict = true) { GlobalMemory.openWeak<Node>(1)?.x }" to "arena cannot",
        )) {
            val result = compile(body)
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { reason in it.message && it.location != null },
                "$body -> ${result.diagnostics}")
        }
    }
}
