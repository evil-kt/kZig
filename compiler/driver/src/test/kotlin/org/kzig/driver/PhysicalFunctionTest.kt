package org.kzig.driver

import com.google.gson.JsonParser
import kotlin.test.*
import org.kzig.core.*

class PhysicalFunctionTest : ConstraintTestSupport() {
    private val same = """
        interface P
        data class A(val n:Int):P
        data class B(val m:Int):P
    """.trimIndent()

    private fun CompilationResult.checkIR(signatures: Int, bodies: Int, logical: Int = signatures) {
        assertTrue(success, diagnostics.toString())
        val index = JsonParser.parseString(outputs.single { it.name.endsWith(".json") }.content).asJsonObject
        val ir = index.getAsJsonObject("genericIR")
        assertEquals(signatures, ir["signatures"].asInt)
        assertEquals(bodies, ir["bodies"].asInt)
        assertEquals(signatures - bodies, ir["avoided"].asInt)
        assertEquals(logical, index.getAsJsonObject("specializations")["logicalFunctions"].asInt)
        assertEquals(bodies, index.getAsJsonObject("specializations")["emittedFunctions"].asInt)
        assertContains(dumps.getValue("analysis"),"generic IR signatures=$signatures bodies=$bodies")
    }

    @Test fun onlyOneBodyIsLoweredPerLayoutWithAllLogicalCallsRetained() {
        val r = accept(buildString {
            appendLine("interface V")
            repeat(64) { i -> appendLine("data class V$i(val x:Int): V") }
            appendLine("fun <T:V> choose(b:Boolean,a:T,z:T):T=if(b)a else z")
            appendLine("@CExport fun use(x:Int):Int { var sum=0")
            repeat(64) { i -> appendLine("sum+=choose(x==0,V$i(x),V$i($i)).x") }
            appendLine("return sum }")
        })
        r.checkIR(64, 1)
        assertTrue(r.diagnostics.single().message.contains("64 argument combinations, 1 implementation"))
        val index=JsonParser.parseString(r.outputs.last().content).asJsonObject
        val calls=index["functions"].asJsonArray.filter { it.asJsonObject["name"].asString=="choose" }
        assertEquals(64,calls.map { it.asJsonObject["symbol"].asString }.distinct().size)
        assertEquals(1,calls.map { it.asJsonObject["implementation"].asString }.distinct().size)
    }

    @Test fun discoverAllTransitiveInstantiationsBeforeChoosingRepresentatives() {
        val code=buildString {
            appendLine(same)
            repeat(23) { appendLine("fun <T:P> f$it(x:T):T=f${it+1}(x)") }
            appendLine("fun <T:P> f23(x:T)=x")
            appendLine("@CExport fun use(x:Int)=f0(A(x)).n+f0(B(x)).m")
        }
        val r=accept(code)
        r.checkIR(48,24)
        val last=code.replace("fun <T:P> f23", "fun <@LowerBound(A::class) T:P> f23")
        reject(last, "f23.T", "cannot use B")
    }

    @Test fun recursivePartitionSplitsOnIdentityButNotTransport() {
        accept("""
            $same
            fun <T:P> f(n:Int,x:T):T=if(n>0)g(n-1,x) else x
            fun <T:P> g(n:Int,x:T):T=f(n,x)
            @CExport fun use(n:Int)=f(1,A(n)).n+f(2,B(n)).m
        """).checkIR(4,2)
        accept("""
            $same
            fun <T:P> f(n:Int,x:T):Any=if(n>0)g(n-1,x) else x
            fun <T:P> g(n:Int,x:T):Any=f(n,x)
            @CExport fun use(n:Int):Int {
                val a=g(1,A(n))
                val b=g(2,B(n))
                return if (a is A && b is B) 1 else 0
            }
        """).checkIR(4,4)
    }

    @Test fun localGenericRecordForcesCLayoutBeforeTheOtherFunctionIsGrouped() {
        val source="""
            interface P
            data class A(val b:Byte,val n:Int):P
            data class B(val b:Byte,val n:Int):P
            @CStruct data class Wire<T:P>(val payload:T)
            fun <T:P> keep(x:T)=x
            fun <T:P> force(x:T):Int { val y=Wire(x); return 1 }
            @CExport fun run(n:Int):Int = keep(A(1,n)).n+keep(B(2,n)).n+force(A(3,n))
        """
        val r=accept(source)
        r.checkIR(3,3)
        assertContains(r.dumps.getValue("analysis"),"generic keep instances=2 implementations=2")
        reject(source.replace("data class A","@MustAuto data class A"),"@MustAuto")
    }

    @Test fun explicitPoliciesAndScalarOffsetsAreRespected() {
        accept("""
            $same
            fun <@Specialized T:P> keep(x:T)=x
            fun <@Erased T:P> dyn(x:T)=x
            @CExport fun use(n:Int)=keep(A(n)).n+keep(B(n)).m+dyn(A(n)).n+dyn(B(n)).m
        """).checkIR(3,3,4)
        val code="""
            @ValueInterface interface P
            data class A(val n:Int):P
            data class B(val n:Long,val m:Long):P
            data class Row<T:P>(val code:Long, @Inline val value:T)
            fun <T:P> get(x:ReadOnlyRef<Row<T>>)=x.value.code
            @CExport fun read(n:Long):Long {
                val a=Row(n,A(1))
                val b=Row(n,B(2,3))
                return get(Ref(a))+get(Ref(b))
            }
        """
        val result=accept(code)
        result.checkIR(2,1)
        assertContains(result.dumps.getValue("analysis"),"shared scalar read @0")
        accept(code.replace("val code:Long","val code:Int").replace("n:Long):Long","n:Int):Int")).checkIR(2,2)
    }

    @Test fun distinctMethodTargetsSplitOnlyTheDependentParameter() {
        val source="""
            interface P { fun score():Int }
            data class A(val n:Int):P { override fun score()=n+1 }
            data class B(val m:Int):P { override fun score()=m-1 }
            fun <K:P,V:P> f(x:K,y:V)=x.score()
            @CExport fun use(n:Int)=f(A(n),B(n))+f(A(n),A(n))+f(B(n),B(n))+f(B(n),A(n))
        """
        accept(source).checkIR(4,2)
    }

    @Test fun localStorageAndConstraintsCannotHideBehindTheFirstCaller() {
        reject("""
            fun <@AllowAnyBound T> cell(n:Int):Int { val slot:T?=null; return n }
            @CExport fun run(n:Int)=cell<Int>(n)+cell<Unit>(n)
        """, "unsupported nullable type")
        reject("""
            interface P
            class ObjectValue(val x:Int):P
            data class Small(val x:Int):P
            fun <T:P> pack(x:T):Any=x
            @NoAlloc fun <T:P> via(x:T):Any=pack(x)
            @CExport fun run(n:Int):Int {
                val a=via(ObjectValue(n))
                val b=via(Small(n))
                return n
            }
        """, "@NoAlloc")
    }
}
