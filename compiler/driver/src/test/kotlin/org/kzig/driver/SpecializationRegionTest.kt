package org.kzig.driver

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.*
import org.kzig.core.*
import java.io.File
import org.junit.jupiter.api.io.TempDir

class SpecializationRegionTest {
    private val compiler = Compiler()
    private val types = """
        interface P { fun score():Int }
        data class A(val x:Int):P { override fun score()=x }
        data class B(val y:Int):P { override fun score()=y+1 }
        data class C(val z:Int):P { override fun score()=z-1 }
    """.trimIndent()

    private fun compile(code:String, enabled:Boolean = true, profile:Boolean = false): CompilationResult {
        val request=CompilationRequest(listOf(SourceInput("Bench.kt","import kzig.*\n"+code.trimIndent())),
            CompilerOptions(emitIndex=true,dumpAnalysis=true,emitHeader=true,analyzeRegions=enabled,profileRegions=profile))
        return compiler.compile(request).also { assertTrue(it.success,it.diagnostics.toString()) }
    }
    private fun CompilationResult.index() = JsonParser.parseString(outputs.single { it.name.endsWith(".json") }.content).asJsonObject
    private fun CompilationResult.regions(name:String): List<JsonObject> =
        index().getAsJsonObject("specializationRegions").getAsJsonArray("functions")
            .map { it.asJsonObject }.single { it["name"].asString == name }
            .getAsJsonArray("regions").map { it.asJsonObject }
    private fun JsonObject.region() = getAsJsonObject("region")
    private fun JsonObject.ports(field:String) = region().getAsJsonArray(field).map { it.asJsonObject["name"].asString }
    private fun JsonObject.decision() = this["decision"].asString

    private fun shape(body:String) = """
        $types
        fun <T:P> compute(v:T):Int {
            $body
        }
        @CExport fun run(n:Int)=compute(A(n))+compute(B(n))+compute(C(n))
    """
    private val loop = """
        var x=v.score()
        var i=0
        while(i<40) { x=(x xor (x ushr 11))*31+17; i++ }
        return x + v.score()
    """

    @Test fun scalarResultsStopTypeDependenceAndLivePortsArePrecise() {
        val r=compile(shape(loop))
        val parts=r.regions("compute")
        val candidate=parts.single { it.decision()=="CANDIDATE" }
        assertEquals("LOOP",candidate.region()["kind"].asString)
        assertEquals(listOf("x"),candidate.ports("inputs"))
        assertEquals(listOf("x"),candidate.ports("outputs"))
        assertEquals(8,candidate.region()["operations"].asInt)
        assertEquals(0,candidate.region().getAsJsonArray("parameters").size())
        assertEquals(16,candidate["duplicateOps"].asInt)
        assertEquals(10,candidate["boundaryOps"].asInt)
        assertEquals(6,candidate["estimatedSavings"].asInt)
        assertEquals(2,parts.count { it.region().getAsJsonArray("sites").size() == 1 })
        val shorter=compile(shape(loop.replace("i<40","i<4"))).regions("compute").single { it.decision()=="CANDIDATE" }
        assertEquals(candidate["duplicateOps"],shorter["duplicateOps"])
    }

    @Test fun ignoreDuplicatesAlreadyRemovedByWholeFunctionSharing() {
        val r=compile("""
            $types
            fun <T:P> pick(seed:Int,a:T,b:T):T {
                var x=seed
                var i=0
                while(i<40) { x=(x xor (x ushr 11))*31+17; i++ }
                return if(x<0) a else b
            }
            @CExport fun run(n:Int)=pick(n,A(n),A(3)).x+pick(n,B(n),B(4)).y
        """)
        assertTrue(r.regions("pick").all { it.decision()=="SINGLE_BODY" && it["estimatedSavings"].asLong==0L })
        val stats=r.index().getAsJsonObject("specializationRegions").getAsJsonObject("stats")
        assertEquals(10,stats["alreadySharedOps"].asInt)
        assertEquals(0,stats["candidates"].asInt)
    }

    @Test fun independentParametersPartitionByTargetAndNotByCrossProduct() {
        val r=compile("""
            $types
            fun <K:P,V:P> combine(k:K,v:V):Int {
                val a=k.score()
                val b=v.score()
                return a+b
            }
            @CExport fun run(n:Int)=combine(A(n),B(n))+combine(A(n),A(n))+combine(B(n),A(n))+combine(B(n),B(n))
        """)
        val regions=r.regions("combine")
        val calls=regions.filter { it.region().getAsJsonArray("sites").size()>0 }
        assertEquals(listOf(0,1),calls.map { it.region().getAsJsonArray("parameters").single().asInt })
        for (call in calls) assertEquals(listOf(2,2),call.getAsJsonArray("groups").map { it.asInt })
        assertNotEquals(calls.first()["groupIds"],calls.last()["groupIds"])
        assertEquals("TOO_SMALL",regions.last().decision())
    }

    @Test fun splitInsideExpressionsButKeepWholeBranches() {
        val r=compile(shape("return ((((((v.score()*31)+1)*31+2)*31+3)*31+4)*31+5)*31+6"))
        val scalar=r.regions("compute").single { it.decision()=="CANDIDATE" }
        assertEquals(12,scalar.region()["operations"].asInt)
        assertEquals(1,scalar.ports("inputs").size)
        assertEquals(listOf("result"),scalar.ports("outputs"))
        val branch=compile(shape("val a=v.score(); return if(a<0) a*3+4 else a*5+6"))
        assertEquals("BRANCH",branch.regions("compute").last().region()["kind"].asString)
    }

    @Test fun rejectExceptionalControlFlowAndLiveMultipleOutputs() {
        val r=compile(shape("""
            var x=v.score()
            var j=0
            while(j<10) { x=(x xor (x ushr 11))*31+17; j++ }
            val b=v.score()
            return x+j+b
        """))
        val many=r.regions("compute").single { it.region()["kind"].asString=="LOOP" }
        assertEquals(setOf("x","j"),many.ports("outputs").toSet())
        assertContains(many.region()["limits"].toString(),"MULTIPLE_OUTPUTS")
        assertEquals("BLOCKED",many.decision())
        for ((body,why) in listOf(
            loop.replace("i++", "if(x<0) break; i++") to "CONTROL",
            loop.replace("*31", "/i") to "THROW",
            "val x=v.score(); return try { x*3+4 } catch(e:Exception){ 0 }" to "THROW"
        )) {
            val regions=compile(shape(body)).regions("compute")
            assertTrue(regions.none { it.decision()=="CANDIDATE" })
            assertTrue(regions.any { why in it.region()["limits"].toString() }, regions.toString())
        }
    }

    @Test fun controlFlagsNeverAffectCodeGenerationOrDeterministicMetadata() {
        val code=shape(loop)
        val off=compile(code,false)
        val on=compile(code)
        val profiled=compile(code,true,true)
        assertFalse(off.index().has("specializationRegions"))
        assertEquals(off.outputs.dropLast(1),on.outputs.dropLast(1))
        val metadata=on.index()
        metadata.remove("specializationRegions")
        assertEquals(off.index(),metadata)
        assertEquals(off.diagnostics,on.diagnostics)
        assertEquals(on.outputs,profiled.outputs)
        assertEquals(on.dumps["analysis"],profiled.dumps["analysis"])
        assertContains(profiled.dumps.getValue("region-profile"),"regionAllocatedBytes=")
        val pinned=compile(code.replace("<T:P>", "<@Specialized T:P>"))
        assertTrue(pinned.regions("compute").all { it.decision()=="PINNED" })
    }

    @Test fun blockingStorageAndExpensiveBoundariesAreNotRecommendations() {
        val r=compile("""
            $types
            fun <T:P> box(x:T):Any=x
            fun <T:P> many(v:T,a:Int,b:Int,c:Int,d:Int,e:Int,f:Int,g:Int):Int {
                val k=v.score()
                return k+a+b+c+d+e+f+g
            }
            fun <T:P> read(v:T,a:ReadOnlyRef<Int>):Int {
                val key=v.score()
                return a.value+key
            }
            @CExport fun run(n:Int):Int {
                val a=box(A(n))
                val b=box(B(n))
                return many(A(n),n,0,1,2,3,4,5)+many(B(n),n,0,1,2,3,4,5)
            }
        """)
        assertContains(r.regions("box").single().region()["limits"].toString(),"MEMORY")
        val large=r.regions("many").last()
        assertEquals("COST",large.decision())
        assertEquals(8,large.ports("inputs").size)
        val unused=r.regions("read")
        assertTrue(unused.all { it.decision()=="UNREACHED" })
        assertTrue(unused.any { "MEMORY" in it.region()["limits"].toString() })
    }

    @Test fun cachedDeclarationsRemainStable(@TempDir dir:File) {
        val code=shape(loop)
        val request=CompilationRequest(listOf(SourceInput("Bench.kt","import kzig.*\n"+code)),
            CompilerOptions(emitIndex=true, dumpAnalysis=true, analyzeRegions=true, cacheDirectory=dir.absolutePath))
        val first=compiler.compile(request)
        val second=compiler.compile(request)
        assertTrue(first.success && second.success,second.diagnostics.toString())
        assertEquals(first.outputs,second.outputs)
        assertTrue(second.cacheEvents.any { it.startsWith("hit:") },second.cacheEvents.toString())
        assertTrue(second.regions("compute").any { it.decision()=="CANDIDATE" })
    }
}
