package org.kzig.driver

import com.google.gson.JsonParser
import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import java.io.File
import kotlin.test.*

class PartialSpecializationTest {
    private val compiler = Compiler()
    private val types = """
        interface P { fun number(): Int }
        data class A(val n:Int):P { override fun number()=n }
        data class B(val n:Int):P { override fun number()=n+1 }
        data class C(val n:Int):P { override fun number()=n-1 }
    """.trimIndent()
    private val loop = """
        var x = v.number()
        var i = 0
        while(i < 5) { x = (x xor (x ushr 11))*31+1; i++ }
        return v.number() + x
    """.trimIndent()

    private fun program(body: String) = """
        $types
        fun <T:P> mix(v:T):Int {
            $body
        }
        @CExport fun run(n:Int)=mix(A(n))+mix(B(n))+mix(C(n))
    """.trimIndent()

    private fun compile(code: String, on: Boolean = true, analyzeOnly: Boolean = false): CompilationResult {
        val options = CompilerOptions(emitHeader=true,emitIndex=true,dumpAnalysis=true,
            partialSpecialization=on,analyzeRegions=analyzeOnly)
        return compiler.compile(CompilationRequest(listOf(SourceInput("Demo.kt","import kzig.*\n"+code)),options))
            .also { assertTrue(it.success,it.diagnostics.toString()) }
    }

    private fun CompilationResult.index() = JsonParser.parseString(outputs.last().content).asJsonObject
    private fun CompilationResult.zig() = outputs.first().content
    private fun CompilationResult.helpers() = index().getAsJsonArray("extractedRegions").map { it.asJsonObject }

    @Test fun singleBodyHasOneReachableHelperWithoutChangingThePublicContract() {
        val code=program(loop)
        val off=compile(code,false)
        val on=compile(code)
        val estimated=compile(code,false,true)
        val helper=on.helpers().single()
        val symbol=helper["symbol"].asString
        assertEquals("LOOP",helper["kind"].asString)
        assertEquals("INT",helper["input"].asString)
        assertEquals("INT",helper["output"].asString)
        assertEquals(1, Regex("noinline fn $symbol").findAll(on.zig()).count())
        assertEquals(3, on.index()["functions"].asJsonArray.count { f ->
            f.asJsonObject["calls"].asJsonArray.any { it.asString==symbol }
        })
        assertEquals(3,Regex("while \\(").findAll(off.zig()).count())
        assertEquals(1,Regex("while \\(").findAll(on.zig()).count())
        assertFalse("kzt_partial_" in off.zig())
        assertEquals(off.zig(),estimated.zig())
        assertEquals(off.outputs[1],on.outputs[1])
        assertEquals(off.index()["specializations"],on.index()["specializations"])
        assertEquals(off.index()["capabilities"],on.index()["capabilities"])
        assertEquals(estimated.index()["specializationRegions"],on.index()["specializationRegions"])
        assertContains(on.dumps.getValue("analysis"),"callers=3")
    }

    @Test fun resultCanBeReturnedOrBoundAsANewLocal() {
        val returned=compile(program(loop.replace("v.number() + x","x")))
        assertEquals(1,returned.helpers().size)
        assertContains(returned.zig(),"return kzt_partial_")
        val source=program(loop.replace("var x = v.number()","var x = n"))
            .replace("mix(v:T)", "mix(v:T,n:Int)")
            .replace(Regex("mix\\(([ABC])\\(n\\)\\)"),"mix($1(n),n)")
        val bound=compile(source)
        assertEquals(1,bound.helpers().size)
        assertContains(bound.zig(),"x: i32 = kzt_partial_")
        val bare=compiler.compile(CompilationRequest(listOf(SourceInput("Bare.kt","import kzig.*\n"+source)),
            CompilerOptions(partialSpecialization=true,profile=Profile(runtime=false,gc=false,exceptions=false,threads=false))))
        assertTrue(bare.success,bare.diagnostics.toString())
    }

    @Test fun specializationAndLivenessLimitTheNumberOfCopies() {
        val pinned=program(loop).replace("fun <T:P> mix","fun <@Specialized T:P> mix")
        val hidden=program(loop).replace("+mix(B(n))+mix(C(n))","") +
            "\nprivate fun dead(n:Int)=mix(B(n))+mix(C(n))"
        val single=program(loop).replace("+mix(B(n))+mix(C(n))","")
        for (code in listOf(pinned,hidden,single)) {
            val on=compile(code)
            assertTrue(on.helpers().isEmpty())
            assertEquals(compile(code,false).zig(),on.zig())
        }
    }

    @Test fun noExtractionIfTheWholeFunctionIsAlreadyShared() {
        val code="""
            $types
            fun <T:P> select(v:T,other:T,n:Int):T {
                var x=n
                var j=0
                while(j<40) { x=(x xor (x ushr 11))*31+17; j++ }
                return if(x>0) v else other
            }
            @CExport fun run(n:Int)=select(A(n),A(1),n).n+select(B(n),B(1),n).n
        """
        val on=compile(code)
        assertEquals(1,on.index()["genericIR"].asJsonObject["bodies"].asInt)
        assertTrue(on.helpers().isEmpty())
        assertEquals(compile(code,false).zig(),on.zig())
    }

    @Test fun skipUnprovenEdgesWritesAndUnsupportedControlFlow() {
        for (code in listOf(
            loop.replace("i++","if(x<0) break; i++"),
            loop.replace("*31","/i"),
            loop.replace("i++","x += v.number(); i++"),
            loop.replace("v.number() + x","v.number() + x + i"),
            loop.replace("var i = 0","val alias=Ref(x); var i = 0").replace("v.number() + x","v.number() + x + alias.value"),
            loop.replace("return v.number() + x","i=42; return v.number() + x + i"),
            "return v.number()*31+1",
        )) {
            val source=program(code)
            val on=compile(source)
            assertTrue(on.helpers().isEmpty(),code)
            assertEquals(compile(source,false).zig(),on.zig())
        }
    }

    @Test fun cachePreservesHelperIdentityAndSingleEvaluation(@TempDir dir:File) {
        val src=File(System.getProperty("kzig.testData"),"inputs/Partial.kt").readText()
        val request=CompilationRequest(listOf(SourceInput("Partial.kt",src)),
            CompilerOptions(emitHeader=true,emitIndex=true,dumpAnalysis=true,partialSpecialization=true,
                cacheDirectory=dir.absolutePath))
        val cold=compiler.compile(request)
        val hot=compiler.compile(request)
        assertTrue(cold.success && hot.success,hot.diagnostics.toString())
        assertTrue(hot.cacheEvents.any { it.startsWith("hit:") },hot.cacheEvents.toString())
        assertEquals(cold.outputs,hot.outputs)
        assertEquals(cold.dumps,hot.dumps)
        assertEquals(listOf("LOOP","LOOP","LINEAR","BRANCH","LINEAR"),hot.helpers().map { it["kind"].asString })
        assertContains(hot.zig(),"kzt_partial_4_1(kz_partial_ReadA_next")
    }
}
