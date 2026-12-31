package org.kzig.driver

import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import java.io.File
import kotlin.test.*

class ZigAstTest {
    private val data = File(System.getProperty("kzig.testData"), "inputs")
    private val compiler = Compiler()

    /** Compare everything the caller can observe, including logical spans and companion files. */
    private fun compare(input: SourceInput, options: CompilerOptions = CompilerOptions()): CompilationResult {
        val req = CompilationRequest(listOf(input), options)
        val reference = compiler.compile(req)
        val tree = compiler.compile(req.copy(options = options.copy(zigBackend = ZigBackend.AST)))
        assertTrue(reference.success, reference.diagnostics.toString())
        assertTrue(tree.success, tree.diagnostics.toString())
        assertEquals(reference.diagnostics, tree.diagnostics)
        assertEquals(reference.dumps, tree.dumps)
        assertEquals(reference.outputs, tree.outputs.filterNot { it.name.endsWith(".kzast") })
        val wire = tree.outputs.single { it.name.endsWith(".kzast") }
        assertEquals(options.outputName.removeSuffix(".zig") + ".kzast", wire.name)
        assertEquals(reference.outputs.first().content, wire.content.substringAfter("\n\n"))
        return tree
    }

    private fun CompilationResult.plan() = outputs.single { it.name.endsWith(".kzast") }.content.substringBefore("\n\n")

    @Test fun directTreeHasNoTextTailAndKeepsHeaderIndexAndMappings() {
        val input = SourceInput("目录/算术🌏.kt", data.resolve("Flow.kt").readText())
        val options = CompilerOptions(outputName = "calc.v2.zig", emitHeader = true, emitIndex = true)
        val reference = compiler.compile(CompilationRequest(listOf(input), options))
        val direct = compiler.compile(CompilationRequest(listOf(input), options.copy(
            outputName = "calc.v2.kza", zigBackend = ZigBackend.DIRECT)))
        assertTrue(reference.success && direct.success, direct.diagnostics.toString())
        assertEquals(reference.diagnostics, direct.diagnostics)
        assertEquals(reference.outputs.drop(1), direct.outputs.drop(1))
        val tree = direct.outputs.first()
        assertEquals("calc.v2.kza", tree.name)
        // The Runtime is an imported compilation unit. Application lines shift,
        // but each mapping must still refer to exactly the same Kotlin span.
        assertEquals(reference.outputs.first().mappings.map { it.original }, tree.mappings.map { it.original })
        val parts = tree.content.split("\n\n")
        assertEquals(3, parts.size)
        assertTrue(parts[0].startsWith("kzig-ast-v3 mt:exception/flow\n"))
        assertFalse("export fn " in tree.content)
        val dictionary = parts[1].lines()
        assertEquals(dictionary.size, dictionary.distinct().size)
        val ids = parts[2].trim().split(Regex("\\s+")).map { it.toInt() }
        assertTrue(ids.all { it in 0..dictionary.size })
        val tokens = ids.filter { it > 0 }.map { dictionary[it-1] }
        val binary = parts[0].lines().first { it.startsWith("binary ") }.split(' ')
        assertEquals("*%", tokens[binary[2].toInt()])
        assertFalse("kzt_exception_module" in dictionary)
        assertTrue(ids.count { it == 0 } < reference.outputs.first().content.count { it == '\n' })
        assertEquals("root", parts[0].lines().last().substringBefore(' '))
    }

    @Test fun directIsDeterministicAndDoesNotReuseLegacyMarkers(@TempDir cache: File) {
        val input = SourceInput("Sample.kt", data.resolve("Sample.kt").readText())
        val options = CompilerOptions(cacheDirectory = cache.absolutePath)
        compare(input, options)
        val request = CompilationRequest(listOf(input), options.copy(zigBackend = ZigBackend.DIRECT))
        val cold = compiler.compile(request)
        val hot = compiler.compile(request)
        assertEquals("main.kza", cold.outputs.single().name)
        assertEquals(cold.outputs, hot.outputs)
        assertTrue(cold.cacheEvents.any { it.startsWith("verified:") })
        assertTrue(hot.cacheEvents.any { it.startsWith("hit:") })
        assertEquals(3, cache.walk().count { it.extension == "verified" })
        val bad = compiler.compile(request.copy(sources = listOf(SourceInput("Bad.kt", "fun bad(): Int = false"))))
        assertFalse(bad.success)
        assertTrue(bad.outputs.isEmpty())
    }

    @Test fun physicalFunctionsAndControlFlowAreNodes() {
        val flow = compare(SourceInput("Flow.kt", data.resolve("Flow.kt").readText()),
            CompilerOptions(emitHeader = true, emitIndex = true, dumpAnalysis = true, outputName = "t.flow.zig"))
        val tags = flow.plan().lineSequence().map { it.substringBefore(' ') }.toSet()
        assertTrue(tags.containsAll(listOf("prototype", "function", "loop", "conditional", "break", "continue",
            "call", "return", "binding", "block", "group", "prefix", "binary", "builtin", "result")))
        assertFalse("expression" in tags || "statements" in tags)
        val partial = compare(SourceInput("Partial.kt", data.resolve("Partial.kt").readText()),
            CompilerOptions(partialSpecialization = true, dumpAnalysis = true, emitIndex = true))
        assertContains(partial.outputs.first().content, "noinline fn kzt_partial_")
        assertContains(partial.plan(), "\nloop ")
    }

    @Test fun utf8PositionsAreByteOffsetsEvenInNestedExpressions() {
        val input = SourceInput("目录/算术🌏.kt", """
            import kzig.CExport
            @CExport fun example(`i32`: Int, `fn`: Int): Int =
                if (`i32` > 0) `fn` + `i32` else `fn` - `i32`
        """.trimIndent())
        val result = compare(input)
        val text = result.outputs.first().content.toByteArray()
        val operators = mutableListOf<String>()
        for (line in result.plan().lines().drop(1)) {
            val (tag, start, main, end, _) = line.split(" ")
            assertTrue(start.toInt() <= main.toInt() && main.toInt() < end.toInt() && end.toInt() <= text.size)
            val range = text.decodeToString(main.toInt(), end.toInt(), throwOnInvalidSequence = true)
            when (tag) {
                "function" -> assertTrue(range.startsWith("fn example("))
                "binary" -> operators += range.substringBefore(' ')
            }
        }
        assertEquals(listOf(">", "+%", "-%"), operators)
    }

    @Test fun emptyBodiesKeepTheNextMappingStable() {
        compare(SourceInput("Empty.kt", """
            import kzig.CExport
            @CExport fun first(n: Int): Int {
                var x = 1
                if (n > 1) {} else { x = 2 }
                for (i in 0 until n) {}
                while (false) {}
                do {} while (false)
                return x
            }
            @CExport fun last() {}
        """.trimIndent()))
    }

    @Test fun cacheOraclesAreSeparateButTheIrCanBeShared(@TempDir cache: File) {
        val input = SourceInput("Sample.kt", data.resolve("Sample.kt").readText())
        val options = CompilerOptions(cacheDirectory = cache.absolutePath, emitHeader = true)
        val first = compare(input, options)
        assertTrue(first.cacheEvents.any { it.startsWith("verified:") }, first.cacheEvents.toString())
        val hit = compare(input, options)
        assertEquals(first.outputs, hit.outputs)
        assertTrue(hit.cacheEvents.any { it.startsWith("hit:") }, hit.cacheEvents.toString())
        val source = compiler.compile(CompilationRequest(listOf(input), options))
        assertTrue(source.cacheEvents.any { it.startsWith("hit:") }, source.cacheEvents.toString())
        assertTrue(first.cacheEvents.any { it.startsWith("reuse: src_main") }, first.cacheEvents.toString())
        assertFalse(first.cacheEvents.any { it.startsWith("built:") }, first.cacheEvents.toString())
        assertEquals(2, cache.walk().count { it.extension == "verified" })
    }
}
