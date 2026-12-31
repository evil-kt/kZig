package org.kzig.driver

import com.google.gson.JsonParser
import java.io.File
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*

class SpecializationTest : ConstraintTestSupport() {
    private val values = """
        interface P
        data class A(val n:Int):P
        data class B(val v:Int):P
    """.trimIndent()
    private fun bodies(result:CompilationResult, symbol:String):Int =
        result.outputs.first().content.lineSequence().count { it.trimStart().startsWith("fn kz_${symbol}__") }

    @Test fun transportSharesCodeWhileNominalOperationsStayDistinct() {
        val source = File(System.getProperty("kzig.testData"),"inputs/Sharing.kt").readText()
        val r = compiler.compile(CompilationRequest(listOf(SourceInput("Sharing.kt",source)),
            CompilerOptions(dumpAnalysis=true,emitIndex=true)))
        assertTrue(r.success, r.diagnostics.toString())
        for (name in listOf("choose", "bounce", "sequence", "erased")) assertEquals(1, bodies(r,"sharinglayouts_$name"), name)
        for (name in listOf("relay", "box", "separate", "indirect", "score")) assertEquals(2, bodies(r,"sharinglayouts_$name"), name)
        val analysis = r.dumps.getValue("analysis")
        assertContains(analysis,"sharinglayouts.Packet instances=2 storage=16..32")
        assertContains(analysis,"logicalFunctions=18, emittedFunctions=14, reusedFunctions=4")
        assertContains(analysis,"shared scalar read @0")
        val index = JsonParser.parseString(r.outputs.last().content).asJsonObject
        val functions = index["functions"].asJsonArray.map { it.asJsonObject }
        val choose = functions.filter { it["name"].asString=="sharinglayouts.choose" }
        assertEquals(2,choose.map { it["symbol"].asString }.distinct().size)
        assertEquals(1,choose.map { it["implementation"].asString }.distinct().size)
        assertEquals(2,choose.map { it["typeArguments"].toString() }.distinct().size)
    }

    @Test fun compareTheCallGraphThroughMutualRecursion() {
        val pure = """
            $values
            fun <T:P> one(n:Int,x:T):T = if(n>0) two(n-1,x) else x
            fun <T:P> two(n:Int,x:T):T = one(n,x)
            @CExport fun run(n:Int) = one(2,A(n)).n+one(3,B(n)).v
        """.trimIndent()
        val good=accept(pure)
        for (fn in listOf("one","two")) assertEquals(1,bodies(good,fn))
        val distinct = accept("""
            $values
            fun <T:P> one(n:Int,x:T):Any = if(n>0) two(n-1,x) else x
            fun <T:P> two(n:Int,x:T):Any = one(n,x)
            @CExport fun run(n:Int) = (one(2,A(n)) as A).n+(one(3,B(n)) as B).v
        """)
        for (fn in listOf("one","two")) assertEquals(2,bodies(distinct,fn))
    }

    @Test fun sizeAloneDoesNotSpecifyAbiOrScanners() {
        val unused = accept("""
            interface V
            fun <@AllowAnyBound T> tag() = 1
            @CExport fun run()=tag<Any>()+tag<V>()
        """)
        assertContains(unused.dumps.getValue("analysis"), "valueInstances=0, erasedInstances=1")
        val result=accept("""
            interface Kind
            class Node(val n:Int)
            data class Ints(val i:Long):Kind
            data class Floats(val i:Double):Kind
            data class Owner(val n:Node):Kind
            fun <T:Kind> keep(x:T):T=x
            @CExport fun run(n:Int) = keep(Ints(1)).i.toInt()+keep(Floats(1.0)).i.toInt()+keep(Owner(Node(n))).n.n
        """)
        assertEquals(3,bodies(result,"keep"))
        assertFalse("kzt_repack" in result.outputs.first().content)
        val compatible = accept("""
            interface Kind
            @CStruct data class Wire(val a:Int,val b:Byte)
                :Kind
            data class Internal(val key:Byte,val item:Int):Kind
            fun <T:Kind> keep(x:T):T=x
            @CExport fun run(n:Int)=keep(Wire(n,1)).a+keep(Internal(1,n)).item
        """)
        assertEquals(1,bodies(compatible,"keep"))
    }

    @Test fun readOnlyFieldReuseRequiresMatchingOffsets() {
        val source = """
            @ValueInterface interface P
            data class A(val x:Int):P
            data class B(val x:Long,val y:Long):P
            data class S<T:P>(val key:Int,@Inline val data:T)
            fun <T:P> get(s:ReadOnlyRef<S<T>>) = s.value.key
            @CExport fun run(n:Int):Int {
                val x=S(n,A(1))
                val y=S(n,B(1,2))
                return get(Ref(x))+get(Ref(y))
            }
        """.trimIndent()
        assertEquals(2,bodies(accept(source),"get"))
        val same = accept(source.replace("val key:Int","val key:Long")
            .replace("S(n,", "S(n.toLong(),").replace("run(n:Int):Int","run(n:Int):Long"))
        assertEquals(1,bodies(same,"get"))
        assertContains(same.dumps.getValue("analysis"),"shared scalar read @0")
    }

    @Test fun independentParameterPoliciesPreserveEffects() {
        val code = """
            $values
            fun <@Specialized K:P, V:P> key(k:K,v:V):K=k
            @CExport fun run(n:Int) = key(A(n),A(1)).n+key(A(1),B(2)).n+key(B(3),B(2)).v+key(B(n),A(1)).v
        """.trimIndent()
        val pinned = accept(code)
        assertEquals(2,bodies(pinned,"key"))
        assertContains(pinned.dumps.getValue("analysis"),"key instances=4 implementations=2")
        assertEquals(1,bodies(accept(code.replace("@Specialized ","")),"key"))
        assertEquals(4,bodies(accept(code.replace(" V:P"," @Specialized V:P")),"key"))
        val erased = code.replace(" V:P"," @Erased V:P")
        assertEquals(2,bodies(accept(erased),"key"))
        reject(erased.replace("@CExport","@NoAlloc @CExport"),"@NoAlloc","box")
        reject("$values\nfun <@Erased @Specialized T:P> bad(x:T)=x", "conflicts")
        reject("$values\ninline fun <@Erased reified T:P> bad(x:T)=x","reified")
        reject("$values\nfun <@Erased T:P> bad(x:Array<T>)=x.size", "@Erased","storage")
    }

    @Test fun limitsCountDistinctUsesAndDoNotChangeGeneratedCode() {
        val source = """
            $values
            @SpecializationLimit(1)
            fun <T:P> id(x:T):T=x
            @CExport fun run(n:Int) = id(A(n)).n+id(A(1)).n+id(B(3)).v
        """.trimIndent()
        val result=accept(source)
        val warning = result.diagnostics.single { it.severity==Severity.WARNING }
        assertContains(warning.message,"EXCESSIVE_SPECIALIZATION")
        assertContains(warning.message,"2 argument combinations")
        assertEquals(1,bodies(result,"id"))
        assertEquals(result.outputs.first().content,accept(source.replace("1)\nfun","8)\nfun")).outputs.first().content)
        reject(source.replace("Limit(1)","Limit(1, strict=true)"), "EXCESSIVE_SPECIALIZATION", "limit 1")
        reject("""
            $values
            @SpecializationLimit(1,true) data class Holder<T:P>(val t:T)
            @CExport fun test(n:Int)=Holder(A(n)).t.n+Holder(B(n)).t.v
        ""","EXCESSIVE_SPECIALIZATION","Holder")
    }

    @Test fun erasedForwardingDoesNotDiscardLogicalBounds() {
        val forwarding = """
            $values
            fun <@LowerBound(A::class) T:P> check(x:T) = 0
            fun <T:P> delegate(x:T) = check(x)
            fun <@Erased T:P> caller(x:T) = delegate(x)
        """.trimIndent()
        accept("$forwarding\n@CExport fun use(n:Int)=caller(A(n))")
        reject("$forwarding\n@CExport fun use(n:Int)=caller(A(n))+caller(B(n))","@LowerBound(A)","cannot use B")
        reject("""
            $values
            data class Large(val x:Long, val y:Long):P
            fun <@MaxSize(8) T:P> check(x:T)=1
            fun <@Erased T:P> caller(x:T)=check(x)
            @CExport fun run(n:Long)=caller(Large(n,n))
        ""","@MaxSize(8)","size=16")
        reject("""
            fun <@AllowAnyBound @MaxSize(4) U> check(x:U)=1
            fun <@Erased @AllowAnyBound T> caller(x:T)=check<T?>(x)
            @CExport fun run(n:Int)=caller(n)
        ""","@MaxSize(4)","size=8")
    }

    @Test fun unrelatedDeclarationsHaveNoGlobalInstanceCeiling() {
        val program = buildString {
            appendLine(values)
            repeat(258) { appendLine("data class Slot$it<T:P>(val v:T)\nfun <T:P> id$it(x:T):T=x") }
            appendLine("@CExport fun run(n:Int):Int { var r=0")
            repeat(258) { appendLine("r+=id$it(Slot$it(A(n)).v).n") }
            appendLine("return r+id0(A(n)).n }")
        }
        val r = accept(program)
        assertTrue(r.diagnostics.none { "SPECIALIZATION" in it.message })
        assertContains(r.dumps.getValue("analysis"),"logicalFunctions=258")
    }

    @Test fun cachedImplementationsAndWarningsAreRecomputed(@TempDir dir:File) {
        val lib = SourceInput("lib/Library.kt","package lib\nimport kzig.*\n$values\n@SpecializationLimit(1) fun <T:P> id(x:T):T=x","lib")
        val app = SourceInput("App.kt","import kzig.*\nimport lib.*\n@CExport fun run(n:Int)=id(A(n)).n+id(B(1)).v")
        val request=CompilationRequest(listOf(lib,app), CompilerOptions(emitIndex=true, dumpAnalysis=true, cacheDirectory=dir.absolutePath),
            mapOf("main" to setOf("lib")))
        val first=compiler.compile(request)
        val second=compiler.compile(request)
        assertTrue(first.success,first.diagnostics.toString())
        assertTrue(second.success,second.diagnostics.toString())
        assertEquals(first.outputs,second.outputs)
        assertTrue(second.cacheEvents.any { "hit:" in it },second.cacheEvents.toString())
        assertEquals(1,second.diagnostics.count { "EXCESSIVE_SPECIALIZATION" in it.message })
        assertEquals(1,bodies(second,"lib_id"))
    }
}
