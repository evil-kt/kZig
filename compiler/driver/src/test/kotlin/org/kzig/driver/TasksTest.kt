package org.kzig.driver

import org.kzig.core.*
import java.io.File
import kotlin.test.*

class TasksTest {
    private val compiler = Compiler()
    private val profile = Profile(experimentalTasks = true, gcStress = true)
    private val options = CompilerOptions(dumpAnalysis = true, dumpCapabilities = true, profile = profile)

    private fun compile(body: String, config: CompilerOptions = options): CompilationResult {
        val text = "import kzig.*\nimport kzig.experimental.*\n@CExport fun test(n: Int): Int { $body }"
        return compiler.compile(CompilationRequest(listOf(SourceInput("Job.kt", text)), config))
    }

    @Test fun optInAndStableSpills() {
        val input = File(System.getProperty("kzig.testData")).parentFile.resolve("tasks/Tasks.kt")
        val code = SourceInput(input.name, input.readText())
        val result = compiler.compile(CompilationRequest(listOf(code), options))
        assertTrue(result.success, result.diagnostics.toString())
        assertContains(result.dumps.getValue("analysis"), "phases=3 captures=[seed] spills=[before, added]")
        assertContains(result.dumps.getValue("capabilities"), "experimental-tasks")
        val without = compiler.compile(CompilationRequest(listOf(code)))
        assertTrue(without.diagnostics.any { it.stage == Stage.K2 && it.severity == Severity.ERROR })
        assertTrue(without.outputs.isEmpty())
    }

    @Test fun unsafeSuspendBoundariesAreRejected() {
        val rejected = listOf(
            "var x = n; val a = task { yieldNow(); x }; return a.result()",
            "val x = Ref(n); val a = task { yieldNow(); x.value }; return a.result()",
            "val a = task { if (n > 0) yieldNow(); n }; return a.result()",
            "val a = task { try { yieldNow(); n } finally { throw IllegalStateException() } }; return a.result()",
            "val a = task { yieldNow(); n }; val b = a; return b.result()",
            "val a = task { yieldNow(); n }; return arena { a.resume(); n }",
            "return arena { val a = task { yieldNow(); n }; a.result() }",
        )
        for (body in rejected) {
            val result = compile(body)
            assertFalse(result.success, body)
            assertTrue(result.diagnostics.any { it.stage != Stage.DRIVER && it.location?.path == "Job.kt" }, result.diagnostics.toString())
        }
    }

    @Test fun cancellationRootsRequireGc() {
        val config = options.copy(profile = profile.copy(gcStress = false, gc = false))
        val result = compile("val a = task { yieldNow(); n }; a.resume(); return 0", config)
        assertTrue(result.diagnostics.any { "--no-gc" in it.message }, result.diagnostics.toString())
    }
}
