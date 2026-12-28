package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class RegionEdgeTest {
    private val compiler = Compiler()
    private val base = """
        import kzig.*
        data class Point(var x: Int) { fun move() { x++ } }
        data class Alias(val ref: Ref<Point>)
        class Owner(var x: Int)
        class Wrap(val owner: Owner)
    """.trimIndent()

    private fun build(text: String) = compiler.compile(
        CompilationRequest(listOf(SourceInput("Edge.kt", "$base\n$text")), CompilerOptions(dumpAnalysis = true))
    )

    @Test fun auditEscapes() {
        val cases = listOf(
            "fun hidden() = LocalMemory { Owner(42) }\nfun f() = arena(strict = true) { hidden().x }",
            "fun hidden() = SelfHostMemory.alloc(1)\nfun f() = arena(strict = true) { hidden().value }",
            "class Box(var n: Owner)\nfun hide(n: Owner): Box { val b = Box(Owner(1)); b.n = n; return b }\n" +
                "fun forward(n: Owner) = hide(n)\nfun f() = arena { val n = Owner(1); LocalMemory { forward(n) } }",
            "class Box(var n: Owner)\nfun overwrite(b: Box) { b.n = Owner(3) }\n" +
                "fun f() { val shared = GlobalMemory { Box(Owner(1)) }; overwrite(shared) }",
            "fun f() { var p = Point(1); arena { p.move() } }",
            "fun field(r: Ref<Point>) = Ref(r.x)\nfun f() = arena { var p = Point(1); field(Ref(p)) }",
            "fun first(a: IntArray) = Ref(a[0])\nfun f() = arena { first(IntArray(2)) }",
            "external fun index(): Int\nfun f() = arena(strict = true) { val a = IntArray(1); Ref(a[index()]).value }",
            "fun f() { val p = Point(1); val a = Alias(Ref(p)); a.ref.x++ }",
            "fun f() { val p = Point(1); val a = arrayOf(Ref(p)); a[0].x++ }",
            "fun f() = arena { val x = Owner(1); { x.x } }",
            "fun f() = arena { LocalMemory }",
            "fun f() = arena { val ref = Ref(Point(1)); ref }",
            "fun f() = arena { SelfHostMemory.alloc(Wrap(Owner(1))) }",
            "fun f(n: Owner) = SelfHostMemory.alloc(n)",
            "fun f() = SelfHostMemory.alloc(Wrap(Owner(1)))",
            "fun f() = arena { val item = Owner(42); GlobalMemory { item } }",
            "class Problem(val ref: Owner) : RuntimeException()\nfun f() = arena { throw Problem(Owner(2)) }",
            "suspend fun suspendHere() {}\nsuspend fun f() = arena(strict = true) { suspendHere() }",
        )
        val accepted = cases.filter { code ->
            val result = build(code)
            result.success || result.diagnostics.none { it.severity == Severity.ERROR && it.location != null }
        }
        assertTrue(accepted.isEmpty(), accepted.joinToString("\n"))
    }

    @Test fun rejectImplicitLeaksAndLostBorrowAuthority() {
        for ((code, reason) in listOf(
            "fun f() = SelfHostMemory { Owner(42) }.x" to "release handle",
            "fun make() = Owner(42)\nfun f() = SelfHostMemory { make() }" to "release handle",
            "fun f() = SelfHostMemory { IntArray(1) }" to "release handle",
            "fun attach(p: Long) = SelfHostMemory.attach<Int>(p)\n" +
                "fun f(p: Long) = SelfHostMemory.free(attach(p))" to "cannot free an attached",
            "fun f(p: Long) = arena { SelfHostMemory.attach<Int>(p) }" to "escapes through result",
            "fun f(a: ByteArray) = arena { Ref(a[0]) }" to "escapes through result",
            "fun take(a: IntArray) = Ref(a[0])\nfun f(a: IntArray) = arena { take(a) }" to "escapes through result",
            "fun write(a: Array<Point>) { a[0].x = 0 }\nfun f(a: Array<Point>) = arena { write(a) }" to "cannot write external",
            "fun write(a: Array<Point>) { a[0].move() }\nfun f(a: Array<Point>) = arena { write(a) }" to "cannot write external",
        )) {
            val result = build(code)
            assertTrue(result.diagnostics.any { reason in it.message && it.location != null }, "$code -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
    }

    @Test fun descriptorsStayPrivateEvenIfTheirTargetIsShared() {
        for ((snippet, hint) in listOf(
            "class Outer(val h: GlobalMemoryRef<Owner>)\n" +
                "fun f() { val h = GlobalMemory.root(GlobalMemory { Owner(1) }); GlobalMemory { Outer(h) } }" to "descriptor",
            "fun f() { val h = GlobalMemory.root(GlobalMemory { Owner(1) }); GlobalMemory { arrayOf(h) } }" to "descriptor",
            "fun f() { val a = SelfHostMemory.alloc(Owner(1)); val b = SelfHostMemory.alloc(Owner(2)); " +
                "val p: Ref<Owner> = a; p.value = b.value }" to "manually owned",
            "fun assign(p: Ref<Owner>, o: Owner) { p.value = o }\n" +
                "fun f() { val a = SelfHostMemory.alloc(Owner(1)); val b = SelfHostMemory.alloc(Owner(2)); " +
                "assign(a, b.value) }" to "manually owned",
        )) {
            val result = build(snippet)
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { hint in it.message && it.location != null },
                "$snippet -> ${result.diagnostics}")
        }
    }

    @Test fun rejectPossibleDuplicateRelease() {
        for (snippet in listOf(
            "fun dispose(x: SelfHostMemoryRef<Int>, y: SelfHostMemoryRef<Int>) { SelfHostMemory.free(x); SelfHostMemory.free(y) }\n" +
                "fun test() { val a = SelfHostMemory.alloc(1); dispose(a, a) }",
            "fun test(n: Int) { val a = SelfHostMemory.alloc(1); for (i in 0 until n) SelfHostMemory.free(a) }",
            "fun test(b: Boolean) { val a = SelfHostMemory.alloc(1); if (b) SelfHostMemory.free(a); a.value++ }",
            "fun test() { var a = SelfHostMemory.alloc(1); val b = a; SelfHostMemory.free(a); " +
                "a = SelfHostMemory.alloc(2); b.value++ }",
            "fun test(b: Boolean) { val a = SelfHostMemory.alloc(1); try { if (b) { SelfHostMemory.free(a); return } } " +
                "finally { SelfHostMemory.free(a) } }",
        )) {
            val result = build(snippet)
            assertTrue(result.diagnostics.any { it.stage == Stage.IR && "release" in it.message && it.location != null },
                "$snippet -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
    }

    @Test fun explicitManualObjectCanBeCreatedInAStandardArena() {
        val result = build("""
            fun run(): Int {
                val handle = arena { SelfHostMemory.alloc(Owner(42)) }
                val value = handle.x
                SelfHostMemory.free(handle)
                return value
            }
        """.trimIndent())
        assertTrue(result.success, result.diagnostics.toString())
    }

    @Test fun explicitGlobalFactoryAndValueSnapshot() {
        val result = build("""
            fun makeGlobal(x: Int) = GlobalMemory { Owner(x) }
            fun makeRoot(x: Int) = GlobalMemory.root(makeGlobal(x))
            fun snapshot(x: Int): Int {
                val input = Point(x)
                return arena(strict = true) { input.x }
            }
        """.trimIndent())
        assertTrue(result.success, result.diagnostics.toString())
    }
}
