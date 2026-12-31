package org.kzig.driver

import java.io.File
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*

class AllocationConstraintsTest : ConstraintTestSupport() {
    @TempDir lateinit var scratch: File

    @Test fun fixedViolationsDoNotDependOnReachabilityOrOptimizers() {
        val unreachable = """
            @NoAlloc fun unused(n: Int) = IntArray(n)
            @CExport fun api(n: Int) = n
        """
        val d = reject(unreachable, "@NoAlloc", "unused", "array storage")
        assertEquals(2, d.location?.start?.line)
        assertTrue(d.related.isNotEmpty())
        reject("""
            class Node(val n: Int)
            @NoAlloc @CExport fun api(n: Int) = Node(n).n
        ""","@NoAlloc","new Node",profile=Profile(optimizeTemporaries=true))
        reject("""
            @NoGcAlloc fun unused(n: Int) = GlobalMemory { IntArray(n).size }
            @CExport fun api(n: Int) = n
        ""","@NoGcAlloc","GLOBAL")
    }

    @Test fun constraintsDoNotChangeInferenceOrTheGeneratedProgram() {
        val src = """
            fun double(n:Int) = n+n
            fun make(n:Int) = IntArray(n) { double(it) }
            @CExport fun api(n:Int) = arena(strict=true) { make(n).size }
        """.trimIndent()
        val free = accept(src)
        val constrained = accept(src.replace("fun double","@NoAlloc fun double")
            .replace("fun make","@NoGcAlloc fun make"))
        assertEquals(free.outputs.first().content, constrained.outputs.first().content)
        fun effects(r: CompilationResult) = r.dumps.getValue("analysis").lines().filter { "allocations=" in it }
        assertEquals(3, effects(free).size)
        assertEquals(effects(free), effects(constrained))
        assertContains(constrained.dumps.getValue("analysis"), "constraints=[NoAlloc]")
        assertContains(constrained.outputs.last().content, "\"constraints\"")
        accept("""
            annotation class NoAlloc
            @NoAlloc fun otherAnnotation(n:Int) = IntArray(n)
        """)
    }

    private val inherited = """
        @NoGcAlloc fun create(n: Int): IntArray = IntArray(n)
        fun middle(n: Int): IntArray = create(n)
    """.trimIndent()

    @Test fun everyCallerResolvesItsOwnContext() {
        val ok = "@CExport fun yes(n:Int) = arena(strict=true) { middle(n).size }"
        val bad = "@CExport fun no(n:Int) = middle(n).size"
        val r = accept("$inherited\n$ok", Profile(gc=false,threads=false))
        assertContains(r.dumps.getValue("analysis"), "allocations=[REGION]")
        assertContains(r.dumps.getValue("analysis"), "requiresNonGc=[CURRENT]")
        for (src in listOf("$inherited\n$ok\n$bad", "$inherited\n$bad\n$ok")) {
            val error = reject(src, "@NoGcAlloc", "no -> middle -> create", "LOCAL")
            assertContains(src.lines()[error.location!!.start.line-2], "fun no(")
            assertTrue(error.related.any { it.start.line==2 })
        }
        reject("$inherited\n@CExport fun no(n:Int) = GlobalMemory { middle(n).size }", "GLOBAL", "create")
        reject("$inherited\n@CExport fun no(n:Int) = arena { LocalMemory { middle(n).size } }", "LOCAL")
        reject("@NoAlloc fun illegal(n:Int) = arena { IntArray(n).size }", "@NoAlloc","REGION")
    }

    @Test fun implicitAllocationAndCleanupAreChecked() {
        reject("@NoAlloc fun box(n:Int): Any = n", "box", "@NoAlloc")
        reject("@NoAlloc fun text(n:Int) = \"x=\$n\"", "@NoAlloc", "text")
        reject("@NoAlloc fun ref(n:Int):Ref<Int> { var x=n; return Ref(x) }", "@NoAlloc","escaped borrow")
        reject("@NoAlloc fun cleanup(n:Int) { try { return } finally { IntArray(n) } }", "@NoAlloc","array storage")
        reject("@NoAlloc fun copy(a:IntArray) = arena(input=a) { it.size }", "@NoAlloc","snapshot")
        reject("""
            @NoGcAlloc @CExport fun copy(n: Int) = arena { ArenaComplete(n) }.complete { IntArray(it).size }
        """, "@NoGcAlloc", "LOCAL")
        accept("@NoAlloc fun local(n:Int):Int { var x=n; val p=Ref(x); return p.value }")
    }

    @Test fun knownManualAllocationHasItsOwnDomain() {
        val manual = """
            fun own(n:Int):Int {
                val owned=SelfHostMemory.alloc(n)
                val value=owned.value
                SelfHostMemory.free(owned)
                return value
            }
        """.trimIndent()
        val accepted = accept("@NoGcAlloc $manual")
        assertContains(accepted.dumps.getValue("analysis"), "allocations=[MANUAL]")
        reject("@NoAlloc $manual", "MANUAL", "SelfHostMemory.alloc")
    }

    @Test fun unresolvedFfiIsNotEvidence() {
        for (native in listOf("", "@Isolated ", "@NoEscape ")) {
            reject("${native}external fun native(n:Int):Int\n@NoAlloc fun invoke(n:Int)=native(n)",
                "cannot prove", "@NoAlloc", "native", "external")
        }
        reject("@NoGcAlloc external fun test(x:Int):Int","cannot prove","@NoGcAlloc")
    }

    @Test fun recursionAndVirtualDispatchIncludeEveryImplementation() {
        reject("""
            @NoAlloc fun a(n:Int):Int = if (n>0) b(n-1) else 0
            fun b(n:Int):Int = if (n>0) a(n-1) else IntArray(4).size
        ""","a -> b","array storage")
        reject("""
            interface Read { fun take(n:Int):Int }
            class A:Read { override fun take(n:Int) = n }
            class B:Read { override fun take(n:Int) = IntArray(n).size }
            @NoAlloc fun invoke(x:Read)=x.take(5)
        ""","@NoAlloc","invoke","B.take","array storage")
        reject("""
            interface Read { @NoAlloc fun take(n:Int):Int }
            class B:Read { override fun take(n:Int) = IntArray(n).size }
        ""","Read.take", "B.take", "array storage")
        accept("""
            @NoGcAlloc fun a(n:Int):Int = if(n>0) b(n-1) else IntArray(4).size
            fun b(n:Int):Int = a(n)
            @CExport fun run(n:Int) = arena { a(n) }
        """)
    }

    @Test fun inlineCallbacksAndConcreteGenerics() {
        val combinator = "@NoAlloc inline fun <@AllowAnyBound T> applyIt(block: ()->T):T=block()"
        accept("$combinator\n@CExport fun run(n:Int)=applyIt { n+1 }")
        reject("$combinator\n@CExport fun run(n:Int)=applyIt { IntArray(n).size }","@NoAlloc","applyIt")
        reject("@NoAlloc fun <@AllowAnyBound T> erase(x:T):Any?=x\nfun run(n:Int):Any?=erase(n)","erase","box")
        accept("""
            @NoAlloc inline fun use(a:IntArray, f:(Int)->Int):Int=f(a[0])
            @CExport fun run(n:Int)=use(intArrayOf(n)){ it+1 }
        """)
    }

    @Test fun mutableListGrowthFollowsTheBackingAllocator() {
        val code = """
            @NoGcAlloc fun insert(xs:MutableList<Int>, value:Int) { xs.add(value) }
            fun relay(value:Int, xs:MutableList<Int>) = insert(xs,value)
        """.trimIndent()
        val ok = accept("$code\n@CExport fun run(x:Int)=arena { val a=mutableListOf<Int>(); relay(x,a); a[0] }")
        assertContains(ok.dumps.getValue("analysis"),"requiresNonGc=[PARAMETER(1)]")
        reject("$code\n@CExport fun run(x:Int) { val a=mutableListOf<Int>(); relay(x,a) }","list growth","LOCAL")
        reject("""
            $code
            fun shared(n:Int) = GlobalMemory { mutableListOf(n) }
            @CExport fun run(n:Int) { relay(n,shared(n)) }
        ""","list growth","GLOBAL")
        reject("""
            $code
            @CExport fun run(n:Int) {
                val xs = mutableListOf(n)
                arena { relay(n,xs) }
            }
        ""","list growth","LOCAL")
        reject("@NoAlloc fun put(xs:MutableList<Int>) { xs.add(1) }","@NoAlloc","list growth")
    }

    @Test fun allocationFactsDoNotSwapOwnersInARecursiveCall() {
        val helper = """
            @NoGcAlloc fun append(n:Int, a:MutableList<Int>, b:MutableList<Int>) {
                if (n>0) append(n-1,b,a) else a.add(n)
            }
        """.trimIndent()
        val good = accept("$helper\n@CExport fun run(n:Int) { arena { append(n,mutableListOf(n),mutableListOf(n)) } }")
        val row = good.dumps.getValue("analysis").lines().single { "constraints=[NoGcAlloc]" in it }
        assertContains(row,"PARAMETER(1)")
        assertContains(row,"PARAMETER(2)")
        reject("""
            $helper
            @CExport fun run(n:Int) {
                val xs = mutableListOf(n)
                arena { append(n, mutableListOf(n), xs) }
            }
        ""","list growth","LOCAL")
    }

    @Test fun growingAListInsideAReturnedObjectFollowsItsNestedStorage() {
        val helpers = """
            class Box(val xs:MutableList<Int>)
            fun make(n:Int) = Box(mutableListOf(n))
            fun relay(n:Int) = make(n)
            fun items(box:Box) = box.xs
            @NoGcAlloc fun append(xs:MutableList<Int>) { xs.add(42) }
            @NoGcAlloc fun change(box:Box) { box.xs.add(42) }
        """.trimIndent()
        val shared = helpers.replace("Box(mutableListOf(n))","Box(GlobalMemory { mutableListOf(n) })")
        for (call in listOf("append(box.xs)", "append(items(box))", "change(box)")) {
            val api = "@CExport fun run(n:Int) = arena { val box=relay(n); $call; box.xs[0] }"
            accept("$helpers\n$api")
            reject("$shared\n$api","@NoGcAlloc","list growth","GLOBAL")
        }
    }

    @Test fun growingOuterAndInnerListsUsesDifferentStorage() {
        val src = """
            @NoGcAlloc fun append(xs:MutableList<MutableList<Int>>) { xs[0].add(42) }
            fun forward(ys:MutableList<MutableList<Int>>) = append(ys)
            @CExport fun run(n:Int) = arena {
                val child=mutableListOf(n)
                val xs=mutableListOf(child)
                forward(xs)
                xs[0][0]
            }
        """.trimIndent()
        val good = accept(src)
        assertContains(good.dumps.getValue("analysis"), "requiresNonGc=[CONTENTS(0)]")
        val shared = src.replace("child=mutableListOf(n)", "child=GlobalMemory { mutableListOf(n) }")
        reject(shared,"append","list growth","GLOBAL")
        accept(shared.replace("xs[0].add(42)", "xs.add(mutableListOf(42))"))
        reject("""
            @NoGcAlloc fun append(xs:MutableList<MutableList<Int>>) { xs[0].add(42) }
            fun put(xs:MutableList<MutableList<Int>>, n:Int) { xs.add(GlobalMemory { mutableListOf(n) }) }
            @CExport fun run(n:Int) = arena {
                val xs=mutableListOf<MutableList<Int>>()
                put(xs,n)
                append(xs)
                xs[0][0]
            }
        """, "append","list growth","GLOBAL")
    }

    @Test fun hostBuffersAreDistinctFromGcAndManualAllocations() {
        val main = "fun main() { println(\"test\") }"
        val good = accept("@NoGcAlloc $main")
        assertContains(good.dumps.getValue("analysis"),"allocations=[HOST]")
        reject("@NoAlloc $main", "@NoAlloc","HOST","output buffer")
        reject("@NoGcAlloc fun main() { readLine() }", "@NoGcAlloc","LOCAL","UTF-8 decoding")
    }

    @Test fun gcDescriptorsAndExplicitMemoryScopesAreChecked() {
        reject("""
            class Data(val n:Int)
            @NoGcAlloc fun make(a:Data) = GlobalMemory.root(a)
        ""","LOCAL","global root descriptor")
        val attach = "@NoGcAlloc fun attach(addr:Long) = SelfHostMemory.attach<Int>(addr)"
        reject("$attach\n@CExport fun use(addr:Long) = attach(addr).value","LOCAL","descriptor")
        accept("$attach\n@CExport fun use(addr:Long) = arena { attach(addr).value }")
    }

    @Test fun checkedAcrossModulesAndCacheHits() {
        val lib = SourceInput("lib/Arrays.kt","package arrays\nimport kzig.*\n$inherited", "lib")
        val app = SourceInput("App.kt","import kzig.*\n@CExport fun run(n:Int)=arena { arrays.middle(n).size }")
        val req = CompilationRequest(listOf(lib, app), CompilerOptions(emitIndex=true, dumpAnalysis=true,
            cacheDirectory=scratch.absolutePath),mapOf("main" to setOf("lib")))
        val first = compiler.compile(req)
        val again = compiler.compile(req)
        assertTrue(first.success, first.diagnostics.toString())
        assertEquals(first.outputs,again.outputs)
        assertTrue(again.cacheEvents.any { "hit:" in it }, again.cacheEvents.toString())
        assertContains(again.dumps.getValue("analysis"),"requiresNonGc=[CURRENT]")
        val invalid = compiler.compile(req.copy(sources=listOf(lib,app.copy(
            content="import kzig.*\n@CExport fun run(n:Int) = arrays.middle(n).size"))))
        assertTrue(invalid.outputs.isEmpty())
        val error = invalid.diagnostics.first { it.severity == Severity.ERROR }
        assertEquals("App.kt",error.location?.path)
        assertTrue(error.related.any { it.path=="lib/Arrays.kt" })
    }

    @Test fun rejectProvableAllocationsInUninstantiatedBodies() {
        for (body in listOf(
            "@NoAlloc fun <@AllowAnyBound T> bad(x:T) = IntArray(2)",
            "@NoAlloc inline fun bad(f:()->Int):Int = intArrayOf(1,2).size+f()",
            "fun newArray()=IntArray(2)\n@NoAlloc inline fun bad(f:()->Int):Int=newArray().size+f()",
            "@NoAlloc fun <@AllowAnyBound T> bad(x:T) = arena { IntArray(4).size }",
        )) reject("$body\n@CExport fun mainInt(n:Int)=n","@NoAlloc","bad","array storage")
        reject("""
            @NoGcAlloc inline fun bad(f:()->Int) = GlobalMemory { IntArray(f()).size }
            @CExport fun mainInt(n:Int)=n
        ""","@NoGcAlloc","GLOBAL")
        accept("""
            @NoAlloc fun <@AllowAnyBound T> id(x:T) = x
            @NoAlloc inline fun evaluate(f:()->Int):Int = f()
            @CExport fun api(n:Int)=n
        """)
    }

    @Test fun falseBranchesDoNotCreateAllocationEffects() {
        val src = """
            @NoAlloc fun unreachable(n:Int):Int {
                if (false) return IntArray(n).size
                while (false) { IntArray(n) }
                return if (true) n else IntArray(1).size
            }
        """
        assertContains(accept(src).dumps.getValue("analysis"),"allocations=[]")
        reject(src.replace("if (false)", "if (n>0)"),"@NoAlloc","array storage")
    }

    @Test fun coreSdkAllocationsAreCheckedAtTheUsersCallSite() {
        val core = Profile(sdk=Sdk.CORE)
        accept("""
            @NoAlloc fun checksum(xs:IntArray) = xs.fold(0) { x,y -> x+y }
            @NoGcAlloc fun create(n:Int) = IntArray(n) { it+1 }
            @CExport fun checked(n:Int) = arena(strict=true) { checksum(create(n)) }
        """, core)
        val diagnostic = reject("""
            @NoAlloc fun mapCost(xs:IntArray) = xs.map { it+1 }.sum()
            @CExport fun run(n:Int) = arena { mapCost(intArrayOf(n)) }
        ""","mapCost","array storage",profile=core)
        assertEquals("Main.kt", diagnostic.location?.path)
        assertTrue(diagnostic.related.any { it.module == STDLIB_MODULE })
        reject("""
            @NoAlloc fun <@AllowAnyBound T> bad(x:T) = intArrayOf(1).size
            @CExport fun api(n:Int)=n
        ""","bad","array storage",profile=core)
    }

    @Test fun varargsBelongToTheCallerIncludingUnusedTemplates() {
        val count = "@NoAlloc fun count(vararg n:Int) = n.size"
        accept("$count\n@CExport fun api(n:Int) = count(n)")
        for (args in listOf("", "1,2")) {
            reject("$count\n@NoAlloc fun <@AllowAnyBound T> bad(x:T) = count($args)", "bad","array storage")
            reject("$count\n@NoAlloc fun bad() = count($args)", "bad","array storage")
        }
    }

    @Test fun staticallyKnownTemplateBoxingAndCollectionStorage() {
        val unused = "@CExport fun use(n:Int)=n"
        reject("@NoAlloc fun <@AllowAnyBound T> boxOne(x:T):Any=1\n$unused","boxOne","box Int")
        for (profile in listOf(Profile(), Profile(sdk=Sdk.CORE))) {
            reject("@NoAlloc fun <@AllowAnyBound T> bad(xs:IntArray,x:T)=xs.map { it+1 }.size\n$unused",
                "@NoAlloc","bad",profile=profile)
            accept("@NoAlloc fun <@AllowAnyBound T> ok(xs:IntArray,x:T)=xs.fold(0) { a,b -> a+b }\n$unused",profile)
        }
    }

    @Test fun cyclesMustReachAnActualAllocationContext() {
        val cycle = """
            @NoGcAlloc fun a(n:Int):Int = if (n==0) IntArray(2).size else b(n-1)
            fun b(n:Int):Int = a(n)
        """.trimIndent()
        reject(cycle,"cannot prove @NoGcAlloc","recursive")
        reject("$cycle\nfun start(n:Int) = if (false) arena { b(n) } else n","cannot prove","recursive")
        accept("$cycle\nfun start(n:Int) = arena { b(n) }")
        reject("$cycle\nfun start(n:Int) = b(n)", "LOCAL","@NoGcAlloc")
    }

    @Test fun compilerConcretizesMemoryScopeAndInlineCallbackAtTheUseSite() {
        val scoped = "@NoGcAlloc fun inScope(scope: MemoryScope, x: Int):Int = scope { IntArray(x).size }"
        reject("$scoped\n@CExport fun api(n:Int) = inScope(GlobalMemory,n)", "@NoGcAlloc","GLOBAL","inScope")
        val callbacks = """
            @NoGcAlloc inline fun checked(f:()->Int):Int=f()
            inline fun forward(f:()->Int):Int=checked(f)
        """.trimIndent()
        accept("$callbacks\n@CExport fun api(n:Int) = arena { forward { IntArray(n).size } }")
        reject("$callbacks\n@CExport fun api(n:Int) = forward { IntArray(n).size }", "@NoGcAlloc", "checked")
    }

    @Test fun callerAllocationsStayOutsideTheCallee() {
        val helper = "@NoAlloc fun size(a:IntArray = IntArray(4)) = a.size"
        accept("$helper\n@CExport fun result(n:Int) = size(IntArray(n))+size()")
        reject("$helper\n@NoAlloc fun caller()=size()", "caller", "array storage")
        reject("$helper\n@NoAlloc fun caller(n:Int)=size(IntArray(n))", "caller", "array storage")
    }
}
