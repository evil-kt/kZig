package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class PointerBoundaryTest {
    private val compiler = Compiler()
    private fun compile(code: String) = compiler.compile(CompilationRequest(listOf(
        SourceInput("Boundary.kt", "import kzig.*\n@CStruct data class Cell(var x: Int)\n$code"),
    ), CompilerOptions(emitHeader = true, profile = Profile(gc = false))))

    @Test fun rejectsOwnershipAndPermissionEscalation() {
        for (text in listOf(
            "@CExport fun bad(p: Ref<Int>) = p.value",
            "@CExport fun bad(p: SelfHostMemoryRef<Int>) = SelfHostMemory.free(p)",
            "fun dispose(p: SelfHostMemoryRef<Int>) = SelfHostMemory.free(p)\n" +
                "@CExport fun bad(p: SelfHostMemoryRef<Int>) = dispose(p)",
            "@CExport fun bad(@CReadOnly p: SelfHostMemoryRef<Cell>) { p.x++ }",
            "@NoEscape external fun write(p: SelfHostMemoryRef<Int>)\n" +
                "@CExport fun bad(p: SelfHostMemoryRef<Int>) { arena { write(p) } }",
            "@CExport fun bad(p: SelfHostMemoryRef<Int>): SelfHostMemoryRef<Int> = p",
            "fun bad(p: Ref<Int>) = p as SelfHostMemoryRef<Int>",
            "fun bad(p: ReadOnlyRef<Cell>) = p as Ref<Cell>",
        )) {
            val result = compile(text)
            assertTrue(result.diagnostics.any { it.severity == Severity.ERROR && it.location != null },
                "$text -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
    }

    @Test fun buffersNeedAConcreteLayoutAndANativeBorrowContract() {
        for ((code, reason) in listOf(
            "external fun save(@CBuffer a: IntArray)" to "@NoEscape",
            "@NoEscape external fun edit(@CBuffer a: Array<out Cell>)" to "projected C buffers",
            "@NoEscape external fun grow(@CBuffer a: ArrayList<Cell>)" to "fixed array",
            "@NoEscape external fun lookup(@CBuffer a: Array<String>)" to "C boundary",
            "@NoEscape external fun slots(@CBuffer a: Array<Int?>)" to "C boundary",
            "data class Item(val x: Int)\n@NoEscape external fun view(@CBuffer a: Array<Item>)" to "@CStruct",
            "@CExport fun export(@CBuffer a: ByteArray) = a.size" to "external function",
            "@Isolated external fun edit(@CBuffer a: IntArray)\nfun f(a: IntArray) = arena { edit(a) }" to "write external",
            "@NoEscape external fun read(@CBuffer @CReadOnly a: IntArray)\n" +
                "fun f() = arena(strict = true) { read(intArrayOf(1)) }" to "unsafe arena call",
        )) {
            val result = compile(code)
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { reason in it.message && it.location != null },
                "$code -> ${result.diagnostics}")
        }
        val output = compile("@NoEscape external fun read(@CBuffer @CReadOnly data: Array<Cell>, data_count: Int): Int")
        assertTrue(output.success, output.diagnostics.toString())
        assertContains(output.outputs.last().content, "const K_Cell * data, int32_t data_count, int32_t arg1")
    }

    @Test fun typedPointersAreUntaggedAtTheBoundary() {
        val result = compile("""
            @NoEscape external fun load(@CReadOnly p: SelfHostMemoryRef<Cell>): Int
            @CExport fun test(@CReadOnly p: SelfHostMemoryRef<Cell>) = load(p)
        """.trimIndent())
        assertTrue(result.success, result.diagnostics.toString())
        val header = result.outputs.last().content
        assertContains(header, "const K_Cell * p")
        assertFalse("kzt_" in header)
        assertContains(result.outputs.first().content, ".raw(K_Cell)")
    }
}
