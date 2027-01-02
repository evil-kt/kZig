package org.kzig.driver

import com.google.gson.JsonParser
import org.kzig.core.*
import java.io.File
import kotlin.test.*

class CorpusTest {
    private val root = File(System.getProperty("kzig.testData"))

    @Test fun everyPositiveExamplePassesRepresentationChecks() {
        val compiler = Compiler()
        val issues = mutableListOf<String>()
        val files = root.resolve("inputs").listFiles()!!.filter { it.extension == "kt" }.sortedBy { it.name }
        assertTrue(files.size >= 20)
        for (file in files) {
            if (root.resolve("diagnostics/${file.nameWithoutExtension}.txt").exists()) continue
            val result = compiler.compile(CompilationRequest(
                listOf(SourceInput(file.name, file.readText())),
                CompilerOptions(emitHeader = true, emitIndex = true, dumpCapabilities = true),
            ))
            if (!result.success) {
                issues += "${file.name}: ${result.diagnostics.joinToString { it.render() }}"
                continue
            }
            assertEquals(listOf("main.zig", "main.h", "main.kzig.json"), result.outputs.map { it.name })
            val index = JsonParser.parseString(result.outputs.last().content).asJsonObject
            assertEquals(1, index.get("schema").asInt)
            assertEquals(file.name, index.getAsJsonArray("sources").single().asJsonObject.get("path").asString)
            assertTrue(index.getAsJsonArray("hints").size() > 0)
            assertTrue(result.outputs.none { it.content.contains("kzig-src-") })
        }
        assertTrue(issues.isEmpty(), issues.joinToString("\n"))
    }

    @Test fun malformedInputsDoNotLeakCompilerExceptions() {
        val compiler = Compiler()
        val examples = listOf(
            "fun foo(",
            "fun missing() = unresolved",
            "fun bad(n: Int): Boolean = n",
            "data class Recursive(val item: Recursive)\nfun f(x: Recursive) = kzig.Ref(x)",
            "fun invalid(x: List<*>) = x.size",
            "fun unsupported() = java.util.UUID.randomUUID()",
            "class X(val y:Int) { val z by lazy { y } }",
            "class A(val n: Int)\nfun bad(x: kzig.Ref<A>) = x as kzig.ReadOnlyRef<Any>",
        )
        for (text in examples) {
            val result = compiler.compile(CompilationRequest(listOf(SourceInput("Broken.kt", text))))
            assertFalse(result.success, text)
            assertTrue(result.outputs.isEmpty())
            assertTrue(result.diagnostics.any { it.location?.path == "Broken.kt" && it.severity == Severity.ERROR },
                "$text: ${result.diagnostics}")
            assertFalse(result.diagnostics.any { "Exception at" in it.message || "compiler failure" in it.message })
        }
    }
}
