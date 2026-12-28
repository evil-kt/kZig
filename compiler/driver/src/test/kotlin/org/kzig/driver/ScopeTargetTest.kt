package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class ScopeTargetTest {
    private val compiler = Compiler()
    private fun compile(code: String, profile: Profile = Profile()) = compiler.compile(CompilationRequest(
        listOf(SourceInput("Scope.kt", """
            import kzig.*
            class Cell(var x: Int)
            class Box(val cell: Cell)
            fun create(scope: MemoryScope, x: Int) = scope { Cell(x) }
            fun wrap(scope: MemoryScope, item: Cell) = scope { Box(item) }
        """.trimIndent() + "\n" + code)),
        CompilerOptions(profile = profile, dumpCapabilities = true),
    ))

    @Test fun staticChoicesAreStillSubjectToChecks() {
        for ((sample, reason) in listOf(
            "fun f() = arena { val c = Cell(42); wrap(LocalMemory, c) }" to "escapes through a store",
            "fun f() = arena(strict = true) { create(GlobalMemory, 42).x }" to "non-isolated",
            "fun f(n: Int) = create(SelfHostMemory, n)" to "release handle",
            "fun f(b: Boolean) = create(if (b) GlobalMemory else LocalMemory, 0)" to "known allocation target",
            "fun f() { var scope: MemoryScope = LocalMemory; scope = GlobalMemory; create(scope, 42) }" to "immutable binding",
            "class Bad(val scope: MemoryScope)" to "cannot be stored",
            "@CExport fun bad(target: MemoryScope) = 42" to "concrete C wrapper",
        )) {
            val result = compile(sample)
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { reason in it.message && it.location != null },
                "$sample -> ${result.diagnostics}")
        }
    }

    @Test fun onlyTheChosenAllocatorIsRequired() {
        val cell = compile("@CExport fun f(n: Int) = create(LocalMemory, n).x", Profile(threads = false))
        assertTrue(cell.success, cell.diagnostics.toString())
        assertContains(cell.dumps.getValue("capabilities"), "local-gc")
        assertFalse("kzt_world" in cell.outputs.single().content)
        val shared = compile("@CExport fun f(n: Int) = create(GlobalMemory, n).x", Profile(threads = false))
        assertTrue(shared.diagnostics.any { "--single-threaded" in it.message })
    }
}
