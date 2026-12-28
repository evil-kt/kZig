package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class ConcurrencyTest {
    private val compiler = Compiler()
    private val header = """
        @file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
        import kotlin.concurrent.atomics.*
        import kzig.*
        class State(var n: Int)
        data class Point(var x: Int)
    """.trimIndent()

    private fun compile(code: String, profile: Profile = Profile()) = compiler.compile(CompilationRequest(
        listOf(SourceInput("Guard.kt", "$header\n$code")), CompilerOptions(dumpCapabilities = true, profile = profile),
    ))

    @Test fun atomicAndMonitorContracts() {
        for ((code, reason) in listOf(
            "fun f(p: Point) = synchronized(p) { 42 }" to "identity",
            "fun f(r: ReadOnlyRef<State>) = synchronized(r.value) { 42 }" to "read-only",
            "fun f() = arena(strict=true) { val s = State(0); synchronized(s) { 42 } }" to "monitor",
            "fun lock(s: State) = synchronized(s) { 42 }\n" +
                "fun f() = arena(strict=true) { lock(State(1)) }" to "unsafe arena call",
            "fun f() { val h = SelfHostMemory.alloc(State(1)); synchronized(h.value) { SelfHostMemory.free(h) } }" to "locked",
            "fun f(r: ReadOnlyRef<AtomicInt>) { r.value.store(0) }" to "read-only",
            "fun mutate(a: AtomicInt) = a.exchange(0)\nfun f(a: AtomicInt) = arena { mutate(a) }" to "cannot write external",
            "fun f(a: AtomicInt) = arena(strict=true) { a.load() }" to "strict arena",
            "fun f(a: AtomicReference<State>) = a.load()" to "unsupported",
        )) {
            val result = compile(code)
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { reason in it.message && it.location != null },
                "$code -> ${result.diagnostics}")
        }
    }

    @Test fun lockRequirementsAndAtomicReads() {
        val disabled = compile("fun f(s: State) = synchronized(s) { s.n }", Profile(threads = false))
        assertTrue(disabled.diagnostics.any { "--single-threaded" in it.message && "monitors" in it.message })
        val reads = compile("fun f(n: AtomicLong) = arena { n.load() }")
        assertTrue(reads.success, reads.diagnostics.toString())
        assertContains(reads.dumps.getValue("capabilities"), "atomics")
        assertFalse("const kzt_Guard" in reads.outputs.single().content)
        val unused = compile("fun dead(s: State) = synchronized(s) { s.n }\n@CExport fun add(x: Int) = x + 2")
        assertTrue(unused.success, unused.diagnostics.toString())
        assertFalse("const kzt_Guard" in unused.outputs.single().content)
    }
}
