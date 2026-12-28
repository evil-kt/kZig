package org.kzig.driver

import org.kzig.core.*
import java.io.File
import kotlin.test.*

class SourceCompilerTest {
    private val data = File(System.getProperty("kzig.testData"))
    private val compiler = Compiler()
    private fun compile(name: String, options: CompilerOptions = CompilerOptions()): CompilationResult {
        val source = SourceInput("$name.kt", data.resolve("inputs/$name.kt").readText())
        return compiler.compile(CompilationRequest(listOf(source), options))
    }

    @Test fun sourceSnapshots() {
        for (name in listOf("Sample", "Arithmetic")) {
            val result = compile(name)
            assertTrue(result.success, result.diagnostics.toString())
            assertEquals(data.resolve("expected/${name.lowercase()}.zig").readText(), result.outputs.single().content)
        }
    }

    @Test fun firAndK2Diagnostics() {
        for (name in listOf("Invalid", "TypeError")) {
            val result = compile(name)
            assertFalse(result.success)
            assertTrue(result.outputs.isEmpty())
            val expected = data.resolve("diagnostics/$name.txt").readText().trim()
            assertTrue(result.diagnostics.any { it.render().startsWith(expected, ignoreCase = true) }, result.diagnostics.toString())
        }
    }

    @Test fun isolatedInvocations() {
        val before = compile("Sample")
        assertTrue(before.success, before.diagnostics.toString())
        assertFalse(compile("TypeError").success)
        assertEquals(before, compile("Sample"))
    }

    @Test fun resolvedHandover() {
        val result = compile("Sample", CompilerOptions(dumpFir = true, dumpIr = true))
        assertTrue(result.success, result.diagnostics.toString())
        assertContains(result.dumps.getValue("fir"), "kt_add")
        val ir = result.dumps.getValue("ir")
        for (text in listOf("c_twice", "[external]", "CExport", "fun plus", "declared in kotlin.Int")) assertContains(ir, text)
        assertFalse("kzig-src-" in ir)
        assertEquals(listOf(6, 9, 12), result.outputs.single().mappings.map { it.original.start.line })
        assertEquals(listOf(2, 5, 10), result.outputs.single().mappings.map { it.generatedLine })
    }

    @Test fun rejectsDuplicateAndUnsupportedSymbols() {
        val files = listOf("a", "b").map { SourceInput("$it.kt", "package $it\nexternal fun same(x: Int): Int") }
        val result = compiler.compile(CompilationRequest(files))
        val error = result.diagnostics.single { it.severity == Severity.ERROR }
        assertContains(error.message, "duplicate C symbol")
        assertEquals("b.kt", error.location?.path)
        assertEquals("a.kt", error.related.single().path)
        val bad = SourceInput("Bad.kt", "fun f(x: Int): Int = x.countOneBits()")
        val failure = compiler.compile(CompilationRequest(listOf(bad)))
        assertTrue(failure.outputs.isEmpty())
        assertTrue(failure.diagnostics.any { it.stage == Stage.IR && it.location?.path == "Bad.kt" }, failure.diagnostics.toString())
    }

    @Test fun rejectsInvalidRequests() {
        val sources = listOf(SourceInput("dir/Foo.kt", "fun f() = 1"))
        for (req in listOf(
            CompilationRequest(emptyList()),
            CompilationRequest(sources + sources),
            CompilationRequest(sources, CompilerOptions(outputName = "../foo.zig")),
            CompilationRequest(listOf(SourceInput("path.txt", ""))),
        )) {
            val result = compiler.compile(req)
            assertEquals(Stage.INPUT, result.diagnostics.single().stage)
            assertFalse(result.success)
        }
    }
}
