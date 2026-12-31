package org.kzig.driver

import com.google.gson.JsonParser
import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import java.io.File
import kotlin.test.*

class DemandRegionTest {
    private val compiler = Compiler()
    private val types = """
        interface P { fun score():Int }
        data class A(val x:Int):P { override fun score()=x }
        data class B(val y:Int):P { override fun score()=y+1 }
        data class C(val z:Int):P { override fun score()=z+2 }
    """.trimIndent()

    private fun build(code:String, full:Boolean=false, profiled:Boolean=false, cache: File?=null):CompilationResult {
        val options = CompilerOptions(partialSpecialization=true, analyzeRegions=full, profileRegions=profiled,
            dumpAnalysis=true, emitHeader=true, emitIndex=true, cacheDirectory=cache?.absolutePath)
        return compiler.compile(CompilationRequest(listOf(SourceInput("Probe.kt","import kzig.*\n"+code)),options))
            .also { assertTrue(it.success,it.diagnostics.toString()) }
    }

    private fun CompilationResult.index() = JsonParser.parseString(outputs.last().content).asJsonObject
    private fun CompilationResult.selection() = index().getAsJsonObject("regionSelection")
    private fun CompilationResult.skipped() = selection().getAsJsonArray("skipped").map { it.asJsonObject["reason"].asString }
    private fun CompilationResult.candidates() = index()["specializationRegions"].asJsonObject["functions"].asJsonArray.flatMap { f ->
        val row=f.asJsonObject
        row["regions"].asJsonArray.mapNotNull { r ->
            val item=r.asJsonObject
            if (item["decision"].asString=="CANDIDATE") row["template"].asInt to item else null
        }
    }
    private fun verify(code:String):CompilationResult {
        val eager=build(code,full=true)
        val demand=build(code)
        assertEquals(eager.diagnostics,demand.diagnostics)
        assertEquals(eager.outputs.dropLast(1),demand.outputs.dropLast(1))
        assertEquals(eager.index()["extractedRegions"],demand.index()["extractedRegions"])
        assertEquals(eager.candidates(),demand.candidates())
        return demand
    }

    @Test fun filterAfterWholeSharingAndKeepOriginalTemplateOrdinals() {
        val code="""
            $types
            fun <T:P> pick(v:T):T=v
            fun <T:P> tiny(v:T)=v.score()+1
            fun <T:P> useful(v:T):Int {
                var x=v.score()
                var i=0
                while (i<6) { x=(x xor (x ushr 5))*17+5; i++ }
                return x
            }
            fun <T:P> never(v:T)=v.score()+1
            @CExport fun run(n:Int) = pick(A(n)).x+pick(B(n)).y+tiny(A(n))+tiny(B(n))+useful(A(n))+useful(B(n))
        """
        val result=verify(code)
        assertEquals(4,result.selection()["templates"].asInt)
        assertEquals(1,result.selection()["analyzed"].asInt)
        assertEquals(listOf("SINGLE_BODY","TOO_SMALL","UNAVAILABLE"),result.skipped())
        assertEquals(2,result.candidates().single().first)
        assertContains(result.outputs.first().content,"noinline fn kzt_partial_2_")
        assertContains(result.dumps.getValue("analysis"),"mode=demand templates=4 analyzed=1 skipped=3")
    }

    @Test fun originalPhysicalPartitionCountsDistinctReachableCarriersOnly() {
        val code="""
            $types
            fun <T:P> heavy(v:T):Int {
                var x=v.score()
                var j=0
                while(j<40) { x=(x xor (x ushr 9))*31+1; j++ }
                return x
            }
            fun <T:P> relay(v:T) = heavy(v)
            @CExport fun run(n:Int) = relay(A(n)) + relay(A(n+1))
            private fun dead(n:Int) = relay(B(n)) + relay(C(n))
        """
        val r=verify(code)
        assertEquals(0,r.selection()["analyzed"].asInt)
        assertEquals(listOf("SINGLE_BODY","SINGLE_BODY"),r.skipped())
        assertTrue(r.index()["extractedRegions"].asJsonArray.isEmpty())
        val both=verify(code.replace("relay(A(n+1))","relay(B(n+1))"))
        assertEquals(1,both.selection()["analyzed"].asInt)
        assertEquals(2,both.candidates().single().second["copies"].asInt)
    }

    @Test fun costBoundIsStrictAndDoesNotRejectAProfitableBoundaryCase() {
        fun code(tail:String, third:String="") = """
            $types
            fun <T:P> mix(v:T):Int = v.score()*3+1+2+3+4+5$tail
            @CExport fun run(n:Int)=mix(A(n))+mix(B(n))$third
        """
        // Seven possible operations, two copies. Even the upper bound
        // only ties the two calls, four scalar transfers and one return.
        assertEquals(listOf("COST"),verify(code("")).skipped())
        val enough=verify(code("+6+7"))
        assertEquals(1,enough.candidates().size)
        assertEquals(1,enough.index()["extractedRegions"].asJsonArray.size())
        val exactlySix=verify(code("", "+mix(C(n))"))
        assertEquals(1,exactlySix.candidates().size)
        val pinned=verify(code("+6+7").replace("<T:P>","<@Specialized T:P>"))
        assertEquals(listOf("PINNED"),pinned.skipped())
    }

    @Test fun recursiveChainsAndErasedTuplesDoNotTriggerAnalysis() {
        val r=verify("""
            $types
            fun <T:P> f(x:T,n:Int):T=if(n>0)g(x,n-1) else x
            fun <T:P> g(x:T,n:Int)=f(x,n)
            fun <@Erased T:P> erased(x:T)=x
            @CExport fun run(n:Int)=f(A(n),3).x+f(B(n),3).y+erased(A(n)).x+erased(B(n)).y
        """)
        assertEquals(0,r.selection()["analyzed"].asInt)
        assertEquals(3,r.skipped().count { it=="SINGLE_BODY" })
        assertEquals(0,r.index()["specializationRegions"].asJsonObject["stats"].asJsonObject["regions"].asInt)
    }

    @Test fun scalarInitializersDoNotDisqualifyAnIndependentLoop() {
        val code="""
            $types
            class Cfg(val n:Int) { val bonus=n+1 }
            fun <T:P> withInit(v:T):Int {
                val c=Cfg(3)
                var x=v.score()
                var i=0
                while (i<11) { x=(x xor (x ushr 11))*31+1; i++ }
                return x + v.score() + c.bonus
            }
            @CExport fun run(n:Int)=withInit(A(n))+withInit(B(n))
        """
        val r=verify(code)
        assertEquals(1,r.candidates().size)
        assertEquals(1,r.index()["extractedRegions"].asJsonArray.size())
        val hidden=code.replace("class Cfg", "fun <X:P> nested(x:X)=x.score()\nclass Cfg")
            .replace("bonus=n+1", "bonus=nested(A(n))")
        val resolved=build(hidden)
        assertContains(resolved.dumps.getValue("analysis"),"generic nested instances=1")
        assertTrue(resolved.index()["extractedRegions"].asJsonArray.isEmpty())
    }

    @Test fun conservativeMethodsRemainEligibleAndReportsSurviveCache(@TempDir dir:File) {
        val src=File(System.getProperty("kzig.testData"),"inputs/Partial.kt").readText()
        val code=src.substringAfter("import kzig.*")
        val expected=verify(code)
        assertEquals(5,expected.candidates().size)
        val first=build(code,cache=dir)
        val hit=build(code,profiled=true,cache=dir)
        assertTrue(hit.cacheEvents.any { it.startsWith("hit:") },hit.cacheEvents.toString())
        assertEquals(first.outputs,hit.outputs)
        assertEquals(first.dumps["analysis"],hit.dumps["analysis"])
        assertContains(hit.dumps.getValue("region-profile"),"regionTimeNs=")
        assertEquals(5,hit.index()["extractedRegions"].asJsonArray.size())
    }
}
