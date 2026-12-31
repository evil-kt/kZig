package org.kzig.driver

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import org.kzig.ir.DependencyFlag as Flag
import java.io.File
import kotlin.test.*

class GenericDependencyTest : ConstraintTestSupport() {
    private val values = """
        @ValueInterface interface P { fun score():Int }
        data class A(val n:Int):P { override fun score()=n+1 }
        data class B(val n:Long):P { override fun score()=n.toInt() }
    """.trimIndent()

    private fun CompilationResult.report(): JsonObject {
        assertTrue(success, diagnostics.toString())
        return JsonParser.parseString(outputs.single { it.name.endsWith(".json") }.content)
            .asJsonObject.getAsJsonObject("genericDependencies")
    }

    private fun JsonObject.decl(name: String): JsonObject =
        getAsJsonArray("declarations").map { it.asJsonObject }.single {
            it["template"].asJsonObject["declaration"].asJsonObject["name"].asString == name
        }

    private fun JsonObject.mask(name: String, index: Int, field: String) =
        decl(name).getAsJsonArray("parameters")[index].asJsonObject[field].asInt

    private fun JsonObject.facts() = getAsJsonArray("facts").map { it.asString }

    @Test fun tracksConsumersOnceWithoutTaintingIntegerArithmetic() {
        val code = """
            $values
            fun <T:P> costly(x:T):Int {
                var n=x.score()
                ${"n=n*31+1\n".repeat(90)}
                return n
            }
            fun <T:P> unused(n:Int)=n+1
            @CExport fun run(n:Int)=costly(A(n))+costly(B(2))+costly(A(n))+unused<A>(n)
        """
        val r = accept(code)
        val report = r.report()
        val stats = report.getAsJsonObject("stats")
        assertEquals(2, stats["sites"].asInt)
        assertEquals(2, stats["templates"].asInt)
        assertEquals(3, stats["instances"].asInt)
        assertEquals(0,report.mask("unused",0,"mask"))
        assertEquals(Flag.REPRESENTATION or Flag.METHOD, report.mask("costly",0,"direct"))
        assertEquals(2,report.facts().count { it.startsWith("target=") })
        assertContains(r.dumps.getValue("analysis"), "METHOD T.score")
    }

    @Test fun distinguishesParametersEvenWhenBothArgumentsAreIdentical() {
        val r = accept("""
            $values
            fun <K:P,V:P> first(k:K,v:V)=k.score()
            fun <X:P,Y:P> flip(x:X,y:Y)=first(y,x)
            @CExport fun run(n:Int)=flip(A(n),A(2))
        """)
        val d = r.report()
        assertEquals(Flag.REPRESENTATION,d.mask("flip",0,"forwarded"))
        assertEquals(Flag.REPRESENTATION or Flag.METHOD,d.mask("flip",1,"forwarded"))
        assertContains(r.dumps.getValue("analysis"),"first<K=Y,V=X>")
    }

    @Test fun resolvesLayoutAfterPropagationIncludingDifferentOffsets() {
        val r = accept("""
            $values
            data class PairBox<K:P,V:P>(val key:K,val other:V)
            fun <K:P,V:P> read(e:ReadOnlyRef<PairBox<K,V>>) = e.value.key.score()
            fun <T:P> size(x:Array<T>):Int=elementStride(x)
            inline fun <reified T:P> make(x:T) = Array(3){x}
            @CExport fun run(n:Int):Int {
                val x=PairBox(A(n),B(10))
                val y=PairBox(B(20),A(n))
                return read(Ref(x))+read(Ref(y))+size(make(A(n)))+size(make(B(20)))
            }
        """)
        val d = r.report()
        assertEquals(Flag.METHOD,d.mask("read",0,"direct"))
        assertEquals(0,d.mask("read",1,"direct"))
        assertTrue(d.mask("read",1,"composite") and Flag.FIELD_OFFSET != 0)
        assertTrue(d.mask("make",0,"mask") and Flag.GC_SCAN != 0)
        assertTrue(d.facts().containsAll(listOf("stride=4","stride=8")))
        assertTrue(d.facts().any { it.startsWith("offset=8 ") })
        assertTrue(d.facts().any { it.startsWith("offset=0 ") })
        assertContains(r.dumps.getValue("analysis"),"FIELD PairBox<K,V>.key")
    }

    @Test fun callerTargetsUseFinalGroupsAndRecursiveMasksConverge() {
        val r = accept("""
            interface P
            data class A(val x:Int):P
            data class B(val y:Int):P
            fun <T:P> one(n:Int,x:T):T=if(n>0)two(n-1,x) else x
            fun <S:P> two(n:Int,x:S):S=one(n,x)
            fun <T:P> tag(n:Int,x:T):Any=if(n>0) relay(n-1,x) else x
            fun <S:P> relay(n:Int,x:S):Any=tag(n,x)
            @CExport fun run(n:Int):Int {
                val a=relay(2,A(n))
                val b=relay(3,B(n))
                return one(2,A(n)).x+one(3,B(n)).y
            }
        """)
        val d = r.report()
        assertEquals(Flag.REPRESENTATION, d.mask("two",0,"forwarded"))
        assertTrue(d.mask("relay",0,"forwarded") and Flag.IDENTITY != 0)
        fun targets(name: String) = d.getAsJsonArray("resolutions").map { it.asJsonObject }
            .filter { it["template"] == d.decl(name)["template"].asJsonObject["id"] }
            .map { it.getAsJsonArray("targets").single().asString }.toSet()
        assertEquals(1, targets("two").size)
        assertEquals(2, targets("relay").size)
        assertTrue(d.facts().containsAll(listOf("box=A","box=B")))
    }

    @Test fun signatureOnlyInstancesAreCachedAndErasedCallsDistinguishReferences() {
        val result = accept("""
            interface P
            data class A(val n:Int):P
            class B(val n:Int):P
            fun <T:P> keep(x:T,y:T)=x
            fun <T:P> box(x:T):Any=x
            fun <@Erased U:P> erase(x:U)=x
            @CExport fun run(n:Int):Int {
                val a=box(A(1))
                val b=box(B(2))
                return keep(A(n),A(1)).n+keep(B(2),B(3)).n+erase(A(3)).n+erase(B(4)).n
            }
        """)
        val report=result.report()
        assertEquals(5,report.getAsJsonArray("resolutions").size())
        assertTrue(report.getAsJsonObject("stats")["cacheHits"].asInt > 0)
        assertTrue(report.facts().containsAll(listOf("object-ref","dynamic-ref","box=A","reuse-handle")))
    }

    @Test fun trackingIsObservationalAndTimingsNeverEnterDeterministicOutputs() {
        val source=File(System.getProperty("kzig.testData"),"inputs/Sharing.kt").readText()
        fun run(on:Boolean,profile:Boolean=false) = compiler.compile(CompilationRequest(
            listOf(SourceInput("Sharing.kt",source)),
            CompilerOptions(dumpAnalysis=true,emitIndex=true,emitHeader=true,
                trackGenericDependencies=on,profileGenerics=profile)))
        val off=run(false)
        val on=run(true)
        val measured=run(true,true)
        assertTrue(off.success && on.success && measured.success)
        assertEquals(on.outputs,measured.outputs)
        assertEquals(on.dumps["analysis"],measured.dumps["analysis"])
        assertContains(measured.dumps.getValue("generic-profile"),"dependencyAllocatedBytes=")
        assertEquals(off.diagnostics,on.diagnostics)
        assertEquals(off.outputs.dropLast(1),on.outputs.dropLast(1))
        assertFalse("DependencyStats" in off.dumps.getValue("analysis"))
        assertEquals(17,on.report().getAsJsonArray("resolutions").size())
    }

    @Test fun coldAndHotModuleDependenciesAreIdentical(@TempDir dir: File) {
        val lib=SourceInput("lib/Api.kt","package lib\nimport kzig.*\n$values\nfun <T:P> dispatch(x:T)=x.score()","lib")
        val source=SourceInput("App.kt","import kzig.*\nimport lib.*\nfun <U:P> via(x:U)=dispatch(x)\n@CExport fun run(n:Int)=via(A(n))+via(B(1))")
        val request=CompilationRequest(listOf(lib,source),
            CompilerOptions(emitIndex=true,dumpAnalysis=true,cacheDirectory=dir.absolutePath),mapOf("main" to setOf("lib")))
        val first=compiler.compile(request)
        val second=compiler.compile(request)
        assertTrue(first.success && second.success, second.diagnostics.toString())
        assertTrue(second.cacheEvents.any { "hit:" in it })
        assertEquals(first.outputs,second.outputs)
        assertEquals(first.dumps,second.dumps)
        assertTrue(second.report().mask("via",0,"forwarded") and Flag.METHOD != 0)
    }

    @Test fun typedEqualityAvoidsFalseBoxingAndErasedDispatchRemainsVirtual() {
        val r = accept("""
            $values
            fun <T:P> same(x:T, y:T)=x==y
            fun <@Erased T:P> cost(x:T)=x.score()
            @CExport fun run(n:Int):Int = if (same(A(n), A(2))) cost(B(3)) else cost(A(n))
        """)
        val d = r.report()
        assertEquals(0, d.mask("same",0,"direct") and Flag.MEMORY)
        assertTrue("equals=A" in d.facts())
        assertTrue("virtual=score" in d.facts())
    }

    @Test fun nestedBindingsRetainCallerSymbolsAndFlattenedFieldsHaveNoSingleOffset() {
        val r = accept("""
            @ValueInterface interface Kind
            data class A(val n:Int, val y:Int):Kind
            data class Cell<T:Kind>(@Inline val item:T):Kind
            fun <U:Kind> keep(x:U):U=x
            fun <T:Kind> wrap(x:T)=keep(Cell(x))
            fun <T:Kind> unpack(c:Cell<T>)=c.item
            @CExport fun run(n:Int)=unpack(wrap(A(n,1))).n
        """)
        val d = r.report()
        assertContains(r.dumps.getValue("analysis"), "keep<U=Cell<T>>")
        assertTrue(d.facts().any { it.startsWith("projection=") && "item.n@" in it && "item.y@" in it })
        assertTrue(d.mask("wrap",0,"forwarded") and Flag.REPRESENTATION != 0)
    }

    @Test fun cachesAreScopedToOneLayoutPlanAndNonGenericCodeHasNoPlan() {
        val src = SourceInput("Layout.kt", """
            import kzig.*
            $values
            data class Row<T:P>(val head:Byte, val data:T)
            fun <T:P> byte(row:ReadOnlyRef<Row<T>>) = row.value.head
            @CExport fun run(n:Int):Byte {
                val row=Row(1, A(n))
                return byte(Ref(row))
            }
        """.trimIndent())
        fun offsets(c:Boolean) = compiler.compile(CompilationRequest(listOf(src),
            CompilerOptions(defaultCStruct = c, emitIndex = true))).report().facts().filter { it.startsWith("offset=") }
        assertEquals(listOf("offset=4 type=BYTE"), offsets(false))
        assertEquals(listOf("offset=0 type=BYTE"), offsets(true))
        val plain=accept("@CExport fun run(x:Int)=x+1")
        assertFalse("DependencyStats" in plain.dumps.getValue("analysis"))
        assertFalse("genericDependencies" in plain.outputs.last().content)
    }
}
