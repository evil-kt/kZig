package org.kzig.driver

import java.io.File
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*

class FunctionConstraintsTest : ConstraintTestSupport() {
    @Test fun noThrowChecksEscapingFailuresAtTheDefinition() {
        val result = accept("""
            fun divide(n:Int) = 40/n
            @NoThrow @CExport fun safe(n:Int) =
                try { divide(n) } catch (e:ArithmeticException) { -1 }
        """)
        val lines = result.dumps.getValue("analysis").lines()
        assertContains(lines.single { "kz_divide" in it && "throws=" in it }, "throws=[ArithmeticException]")
        assertContains(lines.single { it.startsWith("safe:") }, "throws=[]")
        val error = reject("""
            fun divide(n:Int) = 40/n
            fun wrap(n:Int) = divide(n)
            @NoThrow fun unused(n:Int) = wrap(n)
            @CExport fun pass(n:Int) = n
        ""","violated @NoThrow", "unused -> wrap -> divide", "ArithmeticException")
        assertEquals(4,error.location?.start?.line)
        assertTrue(error.related.any { it.start.line == 2 })
        reject("""
            @NoThrow fun illegal(n:Int) = 1%n
            @CExport fun hide(n:Int) = try { illegal(n) } catch(e:Throwable) { 0 }
        ""","@NoThrow on illegal","ArithmeticException")
        accept("""
            @NoThrow fun half(n:Int) = n/2
            @NoThrow fun ieee(n:Double) = 1.0/n
        """)
    }

    @Test fun typedHandlersOnlyCatchMatchingExceptions() {
        val origin = """
            class Broken : RuntimeException()
            fun failIf(n:Int): Int { if (n<0) throw Broken(); return n }
        """.trimIndent()
        accept("$origin\n@NoThrow fun safe(n:Int) = try { failIf(n) } catch(e:RuntimeException) { 0 }")
        reject("$origin\n@NoThrow fun bad(n:Int) = try { failIf(n) } catch(e:ArithmeticException) { 0 }",
            "@NoThrow","Broken")
        accept("""
            $origin
            @NoThrow fun handle(n:Int) = try {
                try { failIf(n) } catch(e:Exception) { throw e }
            } catch(e:Broken) { 5 }
        """)
        reject("""
            $origin
            @NoThrow fun handle(n:Int) = try { failIf(n) }
                catch(e:Broken) { throw IllegalStateException() }
                catch(e:Throwable) { 0 }
        ""","@NoThrow","IllegalStateException")
    }

    @Test fun implicitFailuresAndAllocationErrorsCannotHide() {
        reject("@NoThrow fun access(xs:IntArray,i:Int)=xs[i]", "ArrayIndexOutOfBoundsException")
        accept("@NoThrow fun access(xs:IntArray,i:Int)=try { xs[i] } catch(e:IndexOutOfBoundsException) { -1 }")
        reject("@NoThrow fun present(x:Int?)=x!!", "NullPointerException")
        reject("@NoThrow fun cast(x:Any)=x as Int", "ClassCastException")
        reject("@NoThrow fun number(x:String)=x.toInt()", "NumberFormatException")
        reject("@NoThrow fun make(n:Int)=try { IntArray(n).size } catch(e:Exception) { -1 }",
            "OutOfMemoryError","array storage")
        reject("@NoThrow fun make(n:Int)=try { IntArray(n).size } catch(e:OutOfMemoryError) { -1 }",
            "NegativeArraySizeException")
        accept("@NoThrow fun make(n:Int)=try { IntArray(n).size } catch(e:Throwable) { -1 }")
    }

    @Test fun finallyReplacesPendingControlFlowOnlyIfUnconditional() {
        val body = "try { return 1/n } finally { return 42 }"
        accept("@NoThrow fun total(n:Int):Int { $body }")
        reject("@NoThrow fun bad(n:Int):Int { ${body.replace("return 42","if(n>0) return 42")} }",
            "ArithmeticException")
        reject("@NoThrow fun bad(n:Int):Int { ${body.replace("return 42","throw IllegalStateException()")} }",
            "IllegalStateException")
        reject("@NoThrow fun bad(n:Int):Int { try { return n } finally { 1/n } }",
            "ArithmeticException")
    }

    @Test fun unreachableCatchBodiesDoNotPolluteOtherEffects() {
        accept("""
            @NoThrow @NoAlloc @NoShared @NoBlock
            fun safe(n:Int): Int = try { n+1 } catch(e:Throwable) {
                println("unused")
                GlobalMemory { IntArray(n).size }
            }
            fun main() { safe(1) }
        """)
        val src = """
            fun problem(n:Int) = 1/n
            fun blocking() { println("caught") }
            @NoBlock fun unsafe(n:Int) = try { problem(n) } catch(e:RuntimeException) { blocking(); -1 }
            fun main() { unsafe(1) }
        """.trimIndent()
        reject(src,"unsafe -> blocking","@NoBlock","standard output")
        accept(src.replace("RuntimeException", "IllegalArgumentException"))
    }

    @Test fun noBlockCoversExplicitWaitsButNotAnOrdinaryScope() {
        accept("""
            @NoBlock fun run(n:Int) = arena { IntArray(n).size }
            @NoBlock fun count() = LocalGC.live()
            @NoBlock fun clock() = monotonicNanos()
            fun main() { run(3); count(); clock() }
        """)
        reject("@NoBlock fun main() { readLine() }","@NoBlock","standard input")
        reject("class State(val n:Int)\n@NoBlock fun lock(s:State)=synchronized(s) { s.n }",
            "@NoBlock","synchronized")
        reject("@NoBlock fun collect() = LocalGC.collect()","@NoBlock","LocalGC.collect")
        reject("@NoBlock fun collect() = GlobalGC.collect()","@NoBlock","GlobalGC.collect")
        reject("""
            @OptIn(ExperimentalWorkers::class)
            @NoBlock fun waitFor(n:Int) = parallelInt(n) { it }.size
        ""","@NoBlock","parallelInt join")
    }

    @Test fun noSharedOnlyRequiresNonSharedOperandsThatAreActuallyRead() {
        val reader = """
            class Cell(var n:Int)
            @NoShared fun get(cell:Cell) = cell.n
            fun relay(n:Int, x:Cell) = n+get(x)
        """.trimIndent()
        val local = "@CExport fun local(n:Int) = relay(n,Cell(n))"
        val global = "@CExport fun shared(n:Int) = relay(n,GlobalMemory { Cell(n) })"
        val result = accept("$reader\n$local")
        assertContains(result.dumps.getValue("analysis"), "requiresNonShared=[PARAMETER(1)]")
        for (calls in listOf("$local\n$global","$global\n$local")) {
            val program = "$reader\n$calls"
            val err = reject(program, "@NoShared", "GLOBAL","shared -> relay -> get")
            assertContains(program.lines()[err.location!!.start.line-2],"fun shared")
            assertTrue(err.related.any { it.start.line==3 })
        }
        accept("""
            class Cell(val n:Int)
            @NoShared fun pass(cell:Cell) = cell
            @CExport fun use(n:Int) = pass(GlobalMemory { Cell(n) }).n
        """)
        reject("class Cell(var n:Int)\n@NoShared fun set(x:Cell) { x.n=2 }\n@CExport fun run(n:Int) { set(GlobalMemory { Cell(n) }) }",
            "@NoShared","GLOBAL","field write")
    }

    @Test fun noSharedChecksInheritedAllocationAndExplicitGlobalAccess() {
        reject("@NoShared fun bad(n:Int) = GlobalMemory { n }", "@NoShared","GLOBAL")
        reject("@NoShared fun roots() = GlobalGC.live()", "@NoShared","GLOBAL")
        val create = "@NoShared fun create(n:Int) = IntArray(n).size"
        accept("$create\n@CExport fun ok(n:Int) = create(n)+arena { create(n) }")
        reject("$create\n@CExport fun bad(n:Int) = GlobalMemory { create(n) }","@NoShared","GLOBAL","create")
        accept("@NoShared fun read(n:Int) = n+n\n@CExport fun ok(n:Int) = GlobalMemory { read(n) }")
    }

    @Test fun noSharedChecksAliasesOfRefsAndContainedObjects() {
        val helper = """
            class Node(var n:Int)
            @NoShared fun load(p:Ref<Int>) = p.value
        """.trimIndent()
        accept("$helper\n@CExport fun ok(n:Int):Int { var x=n; return load(Ref(x)) }")
        accept("""
            $helper
            @CExport fun ok(n:Int):Int {
                val x=SelfHostMemory.alloc(n)
                val result=load(x)
                SelfHostMemory.free(x)
                return result
            }
        """)
        reject("""
            $helper
            @CExport fun bad(n:Int):Int {
                val x=GlobalMemory { Node(n) }
                val p=Ref(x.n)
                return load(p)
            }
        ""","@NoShared","GLOBAL")
        reject("""
            class Node(val n:Int)
            class Holder(val node:Node)
            fun create(n:Int) = Holder(GlobalMemory { Node(n) })
            @NoShared fun get(h:Holder) = h.node.n
            @CExport fun bad(n:Int) = get(create(n))
        ""","@NoShared","GLOBAL")
    }

    @Test fun foreignBodiesCannotProveAnyOfTheNewConstraints() {
        for (flag in listOf("NoThrow","NoBlock","NoShared")) {
            reject("@$flag external fun native(n:Int):Int", "cannot prove @$flag", "external")
            reject("@Isolated external fun native(n:Int):Int\n@$flag fun use(n:Int) = native(n)",
                "cannot prove @$flag","native")
        }
    }

    @Test fun inlinedConstraintsUseTheirOwnHandlerBoundaries() {
        val action = "@NoThrow inline fun runChecked(f:()->Int):Int=f()"
        accept("$action\n@CExport fun ok(n:Int)=runChecked { try { 1/n } catch(e:Exception) { 0 } }")
        reject("$action\n@CExport fun bad(n:Int)=try { runChecked { 1/n } } catch(e:Throwable) { 0 }",
            "@NoThrow","runChecked","ArithmeticException")
        accept("""
            @NoThrow inline fun checked(f:()->Int):Int=try { f() } catch(e:Exception) { 0 }
            @CExport fun run(n:Int)=checked { 1/n }
        """)
        reject("@NoBlock inline fun invoke(f:()->Unit) = f()\nfun main() { invoke { println(1) } }",
            "@NoBlock","invoke")
        reject("@NoShared inline fun invoke(f:()->Int):Int=f()\n@CExport fun run(n:Int)=invoke { GlobalGC.live() }",
            "@NoShared","invoke")
    }

    @Test fun uninstantiatedTemplatesRejectKnownViolations() {
        val api = "@CExport fun entry(n:Int)=n"
        reject("@NoThrow fun <@AllowAnyBound T> bad(x:T):Int=throw IllegalArgumentException()\n$api",
            "@NoThrow","IllegalArgumentException")
        reject("@NoThrow inline fun bad(f:()->Int) = 10/f()\n$api","@NoThrow","ArithmeticException")
        reject("@NoThrow fun <@AllowAnyBound T> bad(x:T) = IntArray(1)\n$api","@NoThrow","OutOfMemoryError")
        reject("@NoThrow inline fun bad(f:()->Int) = println(f())\n$api","@NoThrow","output buffer")
        reject("@NoThrow fun <@AllowAnyBound T> bad(x:Long) = SelfHostMemory.attach<Int>(x)\n$api",
            "@NoThrow","IllegalArgumentException")
        reject("class Cell(val n:Int)\n@NoThrow inline fun bad(f:()->Long)=GlobalMemory.open<Cell>(f()).value.n\n$api",
            "@NoThrow","global root descriptor")
        reject("@NoThrow fun <@AllowAnyBound T> bad(n:Int)=try { IntArray(n).size } catch(e:Error) { 0 }\n$api",
            "@NoThrow","NegativeArraySizeException")
        reject("@NoBlock fun <@AllowAnyBound T> bad(x:T) = LocalGC.collect()\n$api","@NoBlock","LocalGC.collect")
        reject("@NoBlock inline fun bad(f:()->Int) = println(f())\n$api","@NoBlock","println")
        reject("@NoShared fun <@AllowAnyBound T> bad(x:T) = GlobalMemory { 1 }\n$api","@NoShared","GLOBAL")
        reject("@NoShared inline fun bad(f:()->Int) = GlobalGC.live()+f()\n$api","@NoShared","GLOBAL")
        accept("""
            @NoThrow fun <@AllowAnyBound T> ok(x:T,n:Int) = try { 10/n } catch(e:ArithmeticException) { -1 }
            @NoThrow fun <@AllowAnyBound T> value(t:T):Int = try { throw IllegalArgumentException() } catch(e:Exception) { 0 }
            @NoThrow fun <@AllowAnyBound T> cleanup(x:T):Int { try { throw IllegalStateException() } finally { return 2 } }
            @NoThrow @NoShared @NoBlock inline fun deferred(f:()->Int) = f()
            @NoThrow inline fun done(f:()->Int):Int { if(true) return f(); throw IllegalStateException() }
            @NoThrow fun <@AllowAnyBound T> doneAlso(x:T):Int { if(true) return 1; throw Error() }
            $api
        """)
    }

    @Test fun recursiveCallsAndOverridesCannotDiscardConstraints() {
        val recursive = """
            fun a(n:Int):Int = if(n>0) b(n-1) else 1/n
            fun b(n:Int):Int = a(n)
        """.trimIndent()
        reject("$recursive\n@NoThrow fun check(n:Int) = b(n)","@NoThrow","check -> b -> a")
        accept("$recursive\n@NoThrow fun check(n:Int) = try { b(n) } catch(e:ArithmeticException) { 0 }")
        reject("""
            interface Reader { @NoThrow fun fetch(n:Int):Int }
            class Bad:Reader { override fun fetch(n:Int) = 1/n }
        ""","@NoThrow","Reader.fetch","Bad.fetch")
        reject("""
            interface Reader { fun fetch(n:Int):Int }
            class Good:Reader { override fun fetch(n:Int) = n }
            class Bad:Reader { override fun fetch(n:Int) = LocalGC.collect() }
            @NoBlock fun use(r:Reader) = r.fetch(1)
        ""","@NoBlock","Bad.fetch","LocalGC.collect")
        reject("""
            interface Reader { @NoShared fun fetch(n:Int):Int }
            class Bad:Reader { override fun fetch(n:Int) = GlobalGC.live() }
        ""","@NoShared","Reader.fetch","GLOBAL")
    }

    @Test fun independentConstraintsOnTheSameSourceCompose() {
        val src = """
            @NoGcAlloc @NoShared @NoBlock @NoThrow
            fun count(n:Int) = try { IntArray(n).size } catch(e:Throwable) { -1 }
            fun bridge(n:Int) = count(n)
        """.trimIndent()
        val result = accept("$src\n@CExport fun run(n:Int)=arena(strict=true) { bridge(n) }", Profile(gc=false))
        assertContains(result.dumps.getValue("analysis"), "requiresNonGc=[CURRENT] requiresNonShared=[CURRENT]")
        reject("$src\n@CExport fun run(n:Int)=bridge(n)", "@NoGcAlloc","LOCAL")
        val allowGc = src.replace("@NoGcAlloc ","")
        reject("$allowGc\n@CExport fun run(n:Int)=GlobalMemory { bridge(n) }", "@NoShared","GLOBAL")
    }

    @Test fun checkedOperationsInArgumentsAndDefaultsBelongToTheCaller() {
        val helper = "@NoThrow @NoBlock @NoShared fun use(n:Int, v:Int=1/n) = v"
        accept("$helper\n@CExport fun api(n:Int) = use(n)")
        reject("$helper\n@NoThrow fun caller(n:Int) = use(n)","@NoThrow on caller","ArithmeticException")
        reject("$helper\n@NoShared fun caller(n:Int) = use(n,GlobalGC.live())","@NoShared on caller","GLOBAL")
        reject("$helper\n@NoBlock fun caller(n:Int) = use(n,LocalGC.collect())","@NoBlock on caller","collect")
    }

    @Test fun everyConstraintIsResolvedBySymbolAndLeavesCodegenAlone() {
        val clean = """
            fun divide(n:Int) = try { 1/n } catch(e:ArithmeticException) { 0 }
            @CExport fun run(n:Int) = divide(n)
        """.trimIndent()
        val baseline = accept(clean)
        val constrained = accept("@NoThrow @NoBlock @NoShared @NoAlloc @NoGcAlloc $clean")
        assertEquals(baseline.outputs.first().content,constrained.outputs.first().content)
        fun actual(r:CompilationResult) = r.dumps.getValue("analysis").lines().filter { "throws=" in it }
        assertEquals(actual(baseline),actual(constrained))
        for (field in listOf("escapingExceptions", "sharedAccesses", "mayBlock", "requiresNonShared")) {
            assertContains(constrained.outputs.last().content,"\"$field\"")
        }
        accept("""
            annotation class NoThrow
            annotation class NoBlock
            annotation class NoShared
            @NoThrow @NoBlock @NoShared fun unchecked(n:Int) = GlobalGC.collect()+1/n
        """)
    }

    @Test fun aPlainBorrowCannotFailTheRootGenerationCheck() {
        val reader = """
            class Cell(val n:Int)
            @NoThrow fun read(r:ReadOnlyRef<Cell>) = r.value.n
            fun relay(r:ReadOnlyRef<Cell>) = read(r)
        """.trimIndent()
        val local = "@CExport fun local(n:Int):Int { var c=Cell(n); return relay(Ref(c)) }"
        val global = "@CExport fun shared(t:Long) = relay(GlobalMemory.open<Cell>(t))"
        val proven = accept("$reader\n$local")
        assertContains(proven.dumps.getValue("analysis"), "requiresNonRoot=[PARAMETER(0)]")
        reject("$reader\n$local\n$global", "@NoThrow on read", "IllegalStateException", "shared -> relay -> read")
        accept("""
            class Cell(val n:Int)
            @NoThrow fun read(r:ReadOnlyRef<Cell>) = try { r.value.n } catch(e:IllegalStateException) { 0 }
            @CExport fun invoke(t:Long) = read(GlobalMemory.open<Cell>(t))
        """)
    }

    @Test fun nonNullCastDoesNotNeedANullHandler() {
        val cast = "@NoThrow fun convert(x:Any) = try { x as Int } catch(e:ClassCastException) { 0 }"
        accept(cast)
        reject(cast.replace("x:Any","x:Any?"), "NullPointerException")
    }

    @Test fun aLocalAliasDoesNotReadUnrelatedSharedChildren() {
        val header = """
            class Node(val n:Int,val child:Node?=null)
            @NoShared fun read(node:Node):Int { val a=node; val b=a; return b.n }
        """.trimIndent()
        val local = "Node(n,GlobalMemory { Node(n) })"
        accept("$header\n@CExport fun run(n:Int)=read($local)")
        reject("$header\nfun child(node:Node)=node.child!!\n@CExport fun run(n:Int)=read(child($local))",
            "@NoShared","GLOBAL")
        reject("""
            class Cell(var n:Int) { @NoShared fun bump() { n++ } }
            @CExport fun run(n:Int):Int { val c=GlobalMemory { Cell(n) }; c.bump(); return c.n }
        ""","@NoShared","Cell.bump","GLOBAL")
        reject("""
            @NoShared fun size(xs:IntArray) = xs.size
            @CExport fun run(n:Int)=size(GlobalMemory { IntArray(n) })
        ""","@NoShared","GLOBAL","collection SIZE")
        accept("@NoShared fun len(s:String)=s.length\n@CExport fun run()=len(\"abc\")")
    }

    @Test fun noEffectsAfterAProvenExit() {
        val guard = """
            @NoBlock @NoThrow @NoShared @NoAlloc
            fun quit(n:Int):Int {
                if (true) return n
                println(1)
                GlobalGC.live()
                throw Error()
            }
            fun main() { quit(1) }
        """.trimIndent()
        accept(guard)
        reject(guard.replace("if (true)","if (n>0)"),"violated")
    }

    @Test fun viewsKeepTheSharedStorageOfTheirBackingCollection() {
        val src = """
            fun reverse(xs:List<Int>) = xs.asReversed()
            @NoShared fun first(xs:List<Int>)=xs[0]
            @NoShared fun count(xs:List<Any>)=xs.size
        """.trimIndent()
        for (call in listOf("first(xs.asReversed())", "first(reverse(xs))", "count(xs)")) {
            val api = "@CExport fun run(n:Int):Int { val xs=mutableListOf(1,n); return $call }"
            accept("$src\n$api")
            val shared = api.replace("mutableListOf(1,n)", "GlobalMemory { mutableListOf(1,n) }")
            reject("$src\n$shared","@NoShared","GLOBAL")
        }
    }

    @Test fun atomicsAndWorkerBoundariesHaveSeparateEffects() {
        val atomic = """
            import kotlin.concurrent.atomics.*
            @OptIn(ExperimentalAtomicApi::class)
            @NoShared @NoBlock fun fetch(x:AtomicInt)=x.load()
            @OptIn(ExperimentalAtomicApi::class)
            @CExport fun run(n:Int)=fetch(AtomicInt(n))
        """.trimIndent()
        accept(atomic)
        reject(atomic.replace("fetch(AtomicInt(n))","fetch(GlobalMemory { AtomicInt(n) })"),
            "@NoShared","GLOBAL","atomic LOAD")
        val worker = """
            @OptIn(ExperimentalWorkers::class)
            @NoThrow fun work() = try { parallelInt(2) { i -> 10/i }.size }
                catch(e:IllegalStateException) { -1 }
                catch(e:OutOfMemoryError) { -2 }
            @CExport fun run()=work()
        """.trimIndent()
        reject(worker,"@NoThrow","ArithmeticException","<worker>")
        accept(worker.replace("10/i","10+i"))
    }

    @Test fun multiModuleCachePreservesEffectiveConstraints(@TempDir dir: File) {
        val dependency = SourceInput("lib/Library.kt","""
            package lib
            import kzig.*
            class Node(val n:Int)
            @NoShared @NoBlock @NoThrow fun read(x:Node)=x.n
            fun wrapper(x:Node)=read(x)
        """.trimIndent(), "lib")
        val main = SourceInput("Main.kt","import kzig.*\n@CExport fun run(n:Int)=lib.wrapper(lib.Node(n))")
        val request = CompilationRequest(listOf(dependency, main),
            CompilerOptions(emitIndex=true, dumpAnalysis=true, cacheDirectory=dir.absolutePath),
            mapOf("main" to setOf("lib")))
        val first = compiler.compile(request)
        val cached = compiler.compile(request)
        assertTrue(first.success,first.diagnostics.toString())
        assertTrue(cached.success,cached.diagnostics.toString())
        assertTrue(cached.cacheEvents.any { "hit:" in it })
        assertEquals(first.outputs, cached.outputs)
        assertContains(cached.dumps.getValue("analysis"),"requiresNonShared=[PARAMETER(0)]")
        val invalid = compiler.compile(request.copy(sources=listOf(dependency, main.copy(
            content="import kzig.*\n@CExport fun run(n:Int)=lib.wrapper(GlobalMemory { lib.Node(n) })"))))
        val error = invalid.diagnostics.first { it.severity==Severity.ERROR }
        assertEquals("Main.kt",error.location?.path)
        assertContains(error.message,"run -> lib.wrapper -> lib.read")
        assertTrue(error.related.any { it.path=="lib/Library.kt" })
    }

    @Test fun directOuterBorrowDoesNotProveNestedReferencesAreNotRoots() {
        val code = """
            class Cell(val n:Int)
            data class Holder(val r:ReadOnlyRef<Cell>)
            @NoThrow fun fetch(box:ReadOnlyRef<Holder>) = box.value.r.value.n
        """.trimIndent()
        accept("""
            $code
            @CExport fun run(n:Int):Int {
                var c=Cell(n)
                var box=Holder(Ref(c))
                return fetch(Ref(box))
            }
        """)
        reject("""
            $code
            @CExport fun bad(token:Long):Int {
                val root=GlobalMemory.open<Cell>(token)
                var box=Holder(root)
                return fetch(Ref(box))
            }
        ""","@NoThrow on fetch","invalid root access","bad -> fetch")
    }
}
