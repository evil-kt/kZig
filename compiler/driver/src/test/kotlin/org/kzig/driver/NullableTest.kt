package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class NullableTest {
    private val compiler = Compiler()

    private fun compile(text: String, profile: Profile = Profile()) =
        compiler.compile(CompilationRequest(listOf(SourceInput("Test.kt", "import kzig.*\n" + text)),
            CompilerOptions(profile = profile, emitHeader = true, dumpLayout = true, dumpCapabilities = true)))

    @Test fun optionalSlotsUseOneAlignedLayout() {
        val value = compile("""
            class Node(val x: Int)
            data class Item(val n: Node)
            data class D(val i: Int?, val item: Item?, val c: Byte?)
            fun size(a: D) = a.i ?: a.item?.n?.x ?: 0
        """.trimIndent())
        assertTrue(value.success, value.diagnostics.toString())
        val line = value.dumps.getValue("layout").lines().single { it.startsWith("D ") }
        assertContains(line, "size=32 align=8")
        assertContains(line, "item@0")
        assertContains(line, "scan=[0]")
    }

    @Test fun rejectUnsafeStorage() {
        for ((source, reason) in listOf(
            "@CStruct data class D(val i: Int?)" to "nullable inline value",
            "data class D(val child: D?)" to "infinite inline layout",
            "class N(val x: Int)\ndata class Wrap(val n: N)\n" +
                "fun f(b: Boolean) = arena { if (b) Wrap(N(1)) else null }" to "arena reference escapes",
            "class N(val x: Int)\ndata class Wrap(val n: N)\n" +
                "fun f(b: Boolean) = SelfHostMemory.alloc<Wrap?>(if (b) Wrap(N(1)) else null)" to "managed references",
        )) {
            val result = compile(source)
            assertTrue(result.outputs.isEmpty(), source)
            assertTrue(result.diagnostics.any { reason in it.message && it.location != null }, "$source ${result.diagnostics}")
        }
    }

    @Test fun pureOptionalDoesNotForceRuntime() {
        val source = "fun maybe(x: Int): Int? = if (x == 0) null else x\n@CExport fun choose(x: Int) = maybe(x) ?: 42"
        val pure = compile(source, Profile(stdlib = false, runtime = false, gc = false, exceptions = false))
        assertTrue(pure.success, pure.diagnostics.toString())
        assertContains(pure.dumps.getValue("capabilities"), "runtime=none")
        val sourceText = pure.outputs.first().content
        assertContains(sourceText, "kzt_Optional(i32)")
        assertFalse("kzt_std" in sourceText)
        assertFalse("kzt_Optional" in pure.outputs.last().content)
    }
}
