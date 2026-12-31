package org.kzig.driver

import kotlin.test.*
import org.kzig.core.*

abstract class ConstraintTestSupport {
    protected val compiler = Compiler()

    private fun compile(source: String, profile: Profile = Profile()): CompilationResult =
        compiler.compile(CompilationRequest(
            listOf(SourceInput("Main.kt", "import kzig.*\n" + source.trimIndent())),
            CompilerOptions(dumpAnalysis = true, emitIndex = true, profile = profile),
        ))

    protected fun accept(source: String, profile: Profile = Profile()): CompilationResult =
        compile(source, profile).also { assertTrue(it.success, it.diagnostics.toString()) }

    protected fun reject(source: String, vararg expected: String, profile: Profile = Profile()): Diagnostic {
        val result = compile(source, profile)
        assertTrue(result.outputs.isEmpty(), "unexpected success: $source")
        val error = result.diagnostics.first { it.severity == Severity.ERROR }
        assertEquals(Stage.IR, error.stage, error.render())
        for (word in expected) assertContains(error.message, word)
        return error
    }
}
