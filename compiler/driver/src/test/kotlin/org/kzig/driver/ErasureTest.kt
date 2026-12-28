package org.kzig.driver

import kotlin.test.*
import org.kzig.core.*

class ErasureTest {
    private val compiler = Compiler()

    private fun compile(code: String) = compiler.compile(CompilationRequest(
        listOf(SourceInput("Test.kt", "import kzig.*\n$code")), CompilerOptions(dumpCapabilities = true),
    ))

    @Test fun reachableTypeTestsBringTheirOwnHelpers() {
        val live = compile("fun check(x: Any?) = x is String\n@CExport fun test(n: Int) = check(n)")
        assertTrue(live.success, live.diagnostics.toString())
        assertContains(live.outputs.single().content, "const kzt_Text = extern struct")
        val dead = compile("fun dead(x: Any?) = x is String\nfun testInt(x: Any) = x is Int\n" +
            "@CExport fun test(n: Int) = testInt(n)")
        assertTrue(dead.success, dead.diagnostics.toString())
        assertFalse("const kzt_Text = extern struct" in dead.outputs.single().content)
        assertFalse("kzt_cast(*kzt_Text," in dead.outputs.single().content)
        assertFalse("string:" in dead.dumps.getValue("capabilities"))
    }

    @Test fun castsCannotRecoverAuthority() {
        for (sample in listOf(
            "@Suppress(\"UNCHECKED_CAST\") fun f(a: Any) = a as? Ref<Int>",
            "@Suppress(\"UNCHECKED_CAST\") fun f(a: Any) = a as? ReadOnlyRef<Int>",
            "@Suppress(\"UNCHECKED_CAST\") fun f(r: ReadOnlyRef<Int>) = r as? MemoryRef<Int>",
            "fun f(r: Ref<Int>): Any? = r",
            "class Node(val n: Int)\nfun f(): Any? = arena { val o: Any? = Node(1); o }",
        )) {
            val result = compile(sample)
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { it.severity == Severity.ERROR &&
                it.stage != Stage.DRIVER && it.location != null }, "$sample -> ${result.diagnostics}")
        }
    }
}
