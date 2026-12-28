package org.kzig.driver

import org.kzig.core.*
import java.io.File
import kotlin.test.*

class GenericsTest {
    private val compiler = Compiler()
    private fun compile(path: String): CompilationResult {
        val input = File(System.getProperty("kzig.testData"), "inputs/$path")
        val options = CompilerOptions(dumpAnalysis = true, dumpLayout = true)
        return compiler.compile(CompilationRequest(listOf(SourceInput(path, input.readText())), options))
            .also { assertTrue(it.success, it.diagnostics.toString()) }
    }

    @Test fun sharedClassImplementationAndValueSpecialization() {
        val result = compile("Generics.kt")
        val stats = result.dumps.getValue("analysis")
        val layout = result.dumps.getValue("layout")
        assertContains(stats, "valueInstances=3, erasedInstances=1, boxSites=5, virtualCalls=1")
        assertEquals(1, layout.lines().count { it.startsWith("poly.Holder<") })
        assertContains(layout, "kotlin.Pair<INT, kotlin.Any>")
        val zig = result.outputs.single().content
        assertEquals(2, zig.lines().count { it.trimStart().startsWith("fn kz_poly_id__") })
        assertContains(zig, "switch (")
        assertContains(zig, "kzt_cast(")
    }

    @Test fun reifiedNeedsInline() {
        val source = SourceInput("Bad.kt", "fun <reified T> bad(value: Any): Boolean = value is T")
        val result = compiler.compile(CompilationRequest(listOf(source)))
        assertTrue(result.diagnostics.any { it.stage == Stage.K2 && "inline" in it.message }, result.diagnostics.toString())
        assertFalse(result.success)
    }

    @Test fun containersKeepOneConcreteLayout() {
        val result = compile("Collections.kt")
        val text = result.outputs.single().content
        assertContains(text, ".ptr(kzt_Seq(K_collection_Item))")
        assertContains(text, ".reverse(")
        assertContains(text, ".duplicate(")
        assertEquals(1, text.lines().count { it.trimStart().startsWith("const K_collection_Item = extern struct") })
        assertContains(result.dumps.getValue("layout"), "size=12 align=4 fields=[kind@0, id@4, flags@8]")
    }
}
