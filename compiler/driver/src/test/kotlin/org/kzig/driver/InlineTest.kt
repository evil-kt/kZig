package org.kzig.driver

import java.io.File
import kotlin.test.*
import org.kzig.core.*

class InlineTest {
    private val root = File(System.getProperty("kzig.testData"), "inline")
    private val compiler = Compiler()
    private fun compile(program: String) = compiler.compile(CompilationRequest(
        listOf(SourceInput("Main.kt", "import kzig.*\nimport api.*\n$program"),
            SourceInput("api/Scoped.kt", root.resolve("api/Scoped.kt").readText(), "api")),
        CompilerOptions(dumpAnalysis = true), mapOf("main" to setOf("api")),
    ))

    @Test fun callerAndInlineOriginAreReportedTogether() {
        for (source in listOf(
            "fun bad() = withCell(42) { it }",
            "data class Alias(val p: SelfHostMemoryRef<Int>)\nfun bad() = withCell(42) { Alias(it) }",
            "fun bad(): SelfHostMemoryRef<Int> { withCell(42) { return it } }",
        )) {
            val result = compile(source)
            val problem = result.diagnostics.firstOrNull { "finally releases" in it.message }
            assertNotNull(problem, "$source -> ${result.diagnostics}")
            assertTrue(problem.related.any { it.path == "Main.kt" }, problem.render())
            assertTrue(result.outputs.isEmpty())
        }
    }

    @Test fun expandedCallbackRetainsItsOwnPermissions() {
        val illegal = compile("class Box(var x: Int)\nfun f(b: Box) = isolatedCopy(b) { b.x }")
        assertTrue(illegal.diagnostics.any { "external managed" in it.message }, illegal.diagnostics.toString())
        val valid = compile("class Box(var x: Int)\nfun f(b: Box) = isolatedCopy(b) { it.x++ }")
        assertTrue(valid.success, valid.diagnostics.toString())
        assertFalse("fun isolatedCopy" in valid.outputs.single().content)
    }

    @Test fun inlineIsCheckedAtTheModuleBoundary() {
        val decl = SourceInput("api/hidden.kt", "package api\ninternal inline fun runIt(f: () -> Int) = f()", "api")
        val use = SourceInput("App.kt", "fun run() = api.runIt { 42 }")
        val result = compiler.compile(CompilationRequest(listOf(decl, use), dependencies = mapOf("main" to setOf("api"))))
        assertTrue(result.diagnostics.any { it.location?.path == use.path && "internal" in it.message })
        assertTrue(result.outputs.isEmpty())
    }
}
