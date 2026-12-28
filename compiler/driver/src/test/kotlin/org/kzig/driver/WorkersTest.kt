package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class WorkersTest {
    private val compiler = Compiler()
    private fun compile(program: String, profile: Profile = Profile(), enable: Boolean = true): CompilationResult {
        val header = if (enable) "@file:OptIn(kzig.ExperimentalWorkers::class)\n" else ""
        return compiler.compile(CompilationRequest(listOf(SourceInput("Parallel.kt",
            header + "import kzig.*\nclass Node(val n: Int)\ndata class Wrapper(val node: Node)\n" + program)),
            CompilerOptions(profile = profile, dumpCapabilities = true)))
    }

    @Test fun workerBoundaryRequiresIndependentInputs() {
        for ((code, reason) in listOf(
            "fun f() { var n = 0; parallelInt(4) { n++ } }" to "worker",
            "fun f() { val n = Node(1); parallelInt(2) { n.n } }" to "independent value",
            "fun f() { val w = Wrapper(Node(1)); parallelInt(2) { w.node.n } }" to "independent value",
            "fun f(n: Int) { val p = Ref(n); parallelInt(1) { p.value } }" to "independent value",
            "fun f() { val p = SelfHostMemory.alloc(1); parallelInt(2) { p.value } }" to "independent value",
            "fun f() { val a = intArrayOf(1); parallelInt(2) { a[0] } }" to "independent value",
            "fun f() = arena(strict = true) { parallelInt(2) { it }.sum() }" to "local context",
            "fun f() = parallelInt(2) { parallelInt(1) { it }.size }" to "nested",
            "fun g() = parallelInt(2) { it }.size\nfun f() = parallelInt(2) { g() }" to "nested",
            "fun g() = parallelInt(2) { it }.size\nfun f(n: Node) = synchronized(n) { g() }" to "holding a monitor",
        )) {
            val result = compile(code)
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { reason in it.message && it.location != null },
                "$code -> ${result.diagnostics}")
        }
    }

    @Test fun activeOnlyForAnOptedInThreadedProgram() {
        val program = "@CExport fun f(n: Int) = parallelInt(2) { it + n }.sum()"
        val enabled = compile(program)
        assertTrue(enabled.success, enabled.diagnostics.toString())
        assertContains(enabled.dumps.getValue("capabilities"), "workers")
        assertContains(enabled.outputs.single().content, "Thread.spawn")
        assertFalse("fn kzt_parallel(" in compile("@CExport fun f() = 1").outputs.single().content)
        val sharedOnly = compile("@CExport fun seen() = GlobalGC.live()").outputs.single().content
        assertFalse("kzt_observe_worker" in sharedOnly)
        assertFalse("kzt_WorkerRegistration" in sharedOnly)
        assertTrue(compile(program, enable = false).diagnostics.any { it.stage == Stage.K2 && it.severity == Severity.ERROR })
        assertTrue(compile(program, Profile(threads = false)).diagnostics.any { "--single-threaded" in it.message })
        assertTrue(compile(program, Profile(gc = false)).diagnostics.any { "--no-gc" in it.message })
    }
}
