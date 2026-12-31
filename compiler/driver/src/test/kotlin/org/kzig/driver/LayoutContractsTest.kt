package org.kzig.driver

import com.google.gson.JsonParser
import java.io.File
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*

class LayoutContractsTest : ConstraintTestSupport() {
    private val leaf = "@CStruct data class A(var x:Byte, var y:Int)"
    private val inner = "$leaf\n@CStruct data class B(var a:A, var z:Byte)"
    private val values = """
        @ValueInterface interface Payload
        data class A(val time:Long, val mask:Int) : Payload
        data class B(val time:Long, val mask:Long) : Payload
    """.trimIndent()

    @Test fun mustAutoRejectsEverySourceOfCLayout() {
        val item = "@MustAuto data class Item(val k:Byte,val n:Int,val z:Byte)"
        accept(item)
        val forced = compiler.compile(CompilationRequest(listOf(SourceInput("Item.kt","import kzig.*\n$item")),
            CompilerOptions(defaultCStruct=true)))
        assertFalse(forced.success)
        assertContains(forced.diagnostics.last().message, "DefaultCStruct")
        assertContains(forced.diagnostics.last().message, "@MustAuto")
        reject("@CStruct $item", "@CStruct","@MustAuto")
        reject("$item\ndata class Pairing(val it:Item)\n@CStruct data class Wire(val p:Pairing)",
            "Wire.p","Pairing.it","Item","@MustAuto")
        reject("@MustAuto class Obj(val n:Int)","@MustAuto")
        reject("$inner\n@CStruct data class Host(@Inline val b:B)", "@Inline","C layout")
        reject("$inner\ndata class Host(@Inline val b:B)\n@CStruct data class Parent(val host:Host)", "Parent.host","@Inline")
    }

    @Test fun physicalPathsMatchDepthAndGcLayout() {
        val input = File(System.getProperty("kzig.testData"),"inputs/Flat.kt").readText()
        val result = compiler.compile(CompilationRequest(listOf(SourceInput("Flat.kt",input)),
            CompilerOptions(emitIndex=true,emitHeader=true,dumpLayout=true)))
        assertTrue(result.success,result.diagnostics.toString())
        val layout = result.dumps.getValue("layout")
        assertContains(layout,"flat.Original value adaptive size=16")
        assertContains(layout,"flat.Shallow value adaptive size=12")
        assertContains(layout,"flat.Deep value adaptive size=8")
        assertContains(layout,"flat.GCRow value adaptive size=16 align=8 fields=[child.owner@0, child.score@8, version@12] scan=[0]")
        val index = JsonParser.parseString(result.outputs.last().content).asJsonObject
        val deep = index["records"].asJsonArray.single { it.asJsonObject["name"].asString=="flat.Deep" }.asJsonObject
        assertTrue(deep["mustAuto"].asBoolean)
        assertEquals(listOf("b.a.y","b.a.x","b.z","flag"),deep["fields"].asJsonArray.map { it.asJsonObject["name"].asString })
        assertContains(result.outputs.first().content,"kzt_projection_")
    }

    @Test fun projectionsAreValuesButOnlyRemainingSlotsHaveAddresses() {
        val deep = "$inner\ndata class Host(@Inline var b:B)"
        reject("$deep\nfun read(h:Host) = Ref(h.b).value.a.y", "@Inline","address")
        reject("$deep\nfun read(h:Host) = Ref(h.b.a).value.y", "@Inline","address")
        accept("$deep\nfun read(h:Host) = Ref(h.b.a.y).value")
        accept(deep.replace("@Inline","@Inline(1)")+"\nfun read(h:Host) = Ref(h.b.a).value.y")
        accept("$deep\nfun read(h:Host):A = h.b.a")
        accept("""
            data class A(var x:Int)
            data class B(@Inline var a:A)
            data class C(@Inline(1) var b:B)
            fun take(c:C) = Ref(c.b.a).value.x
        """)
        reject("""
            data class Val(var x:Int) { fun address() = Ref(this) }
            data class Row(@Inline var v:Val)
            fun bad():Int { var r=Row(Val(1)); return r.v.address().value.x }
        ""","@Inline")
    }

    @Test fun invalidTargetsAndInfiniteLayoutsAreDiagnosed() {
        reject("$leaf\ndata class F(@Inline(0) val x:A)", "depth")
        reject("$leaf\ndata class F(@Inline(-1) val x:A)", "depth")
        reject("class N(val x:Int)\ndata class F(@Inline val x:N)","@Inline")
        reject("data class F(@Inline val x:Any)", "@Inline")
        reject("$leaf\ndata class F(@Inline val x:A?)", "@Inline")
        reject("interface I\ndata class F<T:I>(@Inline val x:T)","@Inline")
        reject("data class F<@AllowAnyBound T>(@Inline val x:T)","@Inline")
        reject("data class A(@Inline(1) val b:B)\ndata class B(val a:A?)","infinite inline layout","A.b -> B.a")
        accept("data class A(@Inline val b:B)\ndata class B(val owner:Ref<A>?)")
        accept("data class A(val x:Int)\ndata class Two(@Inline val a:A,@Inline val b:A)")
    }

    @Test fun valueInterfacesAndEffectiveUpperBound() {
        reject("data class Bad<T>(val x:T)", "@AllowAnyBound")
        reject("fun <T:Any> no(x:T)=x","@AllowAnyBound")
        reject("typealias Top=Any\nfun <T:Top> nope(x:T)=x","@AllowAnyBound")
        accept("data class Box<@AllowAnyBound T>(val x:T)\nfun test(n:Int)=Box(n).x")
        reject("@Target(AnnotationTarget.TYPE_PARAMETER) annotation class AllowAnyBound\ndata class Box<@AllowAnyBound T>(val x:T)","universal upper")
        reject("@ValueInterface class X(val n:Int)","@ValueInterface")
        reject("$values\nclass C(val n:Int):Payload","@ValueInterface")
        reject("$values\ninterface Sub:Payload\n@IdentityClass data class Bad(val n:Int):Sub", "@ValueInterface")
        accept("$values\ninterface Sub:Payload\ndata class Val(val n:Int):Sub")
        reject("$values\ndata class Row<T:Payload>(@Inline val x:T)\nfun f(x:Payload)=Row(x)", "concrete", "@Inline")
        reject("$values\ndata class Row<@Erased T:Payload>(@Inline val x:T)", "@Erased","@Inline")
    }

    @Test fun lowerAndSizeBoundsApplyToClassesAndFunctions() {
        val declarations = """
            interface P
            data class A(val n:Int):P
            data class B(val x:Long):P
        """.trimIndent()
        val lower = "$declarations\nfun <@LowerBound(A::class) T:P> use(x:T)=1"
        accept("$lower\nfun ok(a:A, x:P)=use(a)+use(x)")
        reject("$lower\nfun bad(b:B)=use(b)","@LowerBound(A)","use.T")
        reject("$declarations\ndata class Box<@LowerBound(B::class) T:P>(val v:T)\nfun test(x:A)=Box(x)",
            "Box.T","@LowerBound(B)")
        reject("$declarations\nfun <@LowerBound(String::class) T:P> no(x:T)=1","exceeds upper")
        reject("$declarations\nfun <@MinSize(8) T:P> use(x:T)=1\nfun test(a:A)=use(a)","@MinSize(8)","size=4")
        reject("$declarations\ndata class Box<@MaxAlign(4) T:P>(val v:T)\nfun test(x:B)=Box(x)","@MaxAlign(4)","align=8")
        reject("$declarations\ninline fun <@MaxSize(4) T:P> call(x:T, f:(T)->Int)=f(x)\nfun test(b:B)=call(b){ 1 }",
            "@MaxSize(4)","call.T")
        reject("@MinSize(10) @MaxSize(8) data class A(val n:Int)","inconsistent")
        reject("@MaxAlign(6) data class A(val n:Int)","power of two")
    }

    @Test fun inferredAndDeclaredBoundsMeasureDifferentLayouts() {
        val packet = "data class Packet<@MaxSize(16) T:Payload>(@Inline val payload:T,val tag:Int)"
        val api = "@CExport fun test(n:Int) = Packet(A(1,n),2).tag+Packet(B(1,2),n).tag"
        val normal = accept("$values\n$packet\n$api")
        assertContains(normal.dumps.getValue("analysis"),"Packet instances=2 storage=16..24 T[size=16..16 align=8..8]")
        reject("$values\n@MaxSize(16) $packet\n$api","Packet<B>","@MaxSize(16)","size=24")
        reject("""
            @MaxSize(8) data class Item(val k:Byte,val n:Int,val f:Byte)
            @CStruct data class Wire(val x:Item)
        ""","Wire.x","@MaxSize(8)","size=12")
    }

    @Test fun representationsAreCheckedAfterCPropagationAndBeforeErasure() {
        val source = """
            interface Item
            data class Local(val x:Int):Item
            class Player(val n:Int):Item
        """.trimIndent()
        reject("$source\nfun <@CStructOnly T:Item> read(t:T)=0\nfun f(n:Int)=read(Local(n))","@CStructOnly")
        accept("$source\n@CStruct data class Outer(val value:Local)\nfun <@CStructOnly T:Item> read(t:T)=0\nfun f(n:Int)=read(Local(n))")
        reject("$source\nfun <@ValueOnly T:Item> read(t:T)=0\nfun f(n:Int)=read(Player(n))","@ValueOnly")
        reject("$source\nfun <@IdentityOnly T:Item> read(t:T)=0\nfun f(n:Int)=read(Local(n))","@IdentityOnly")
        val result=accept("$source\ndata class Cell<@Erased T:Item>(val item:T)\nfun f(n:Int)=Cell(Local(n)).item.x")
        assertContains(result.dumps.getValue("analysis"), "Cell instances=1 storage=8..8 T[size=4..4")
        reject("$source\n@CStruct data class Cell<@Erased T:Item>(val item:T)\nfun f(n:Int)=Cell(Local(n)).item.x",
            "erased value in C layout")
    }

    @Test fun aReadOnlyBorrowCanCrossAFieldButNotAProjection() {
        accept("""
            $leaf
            data class Cell(@Inline val a:A)
            @NoAlloc @NoThrow fun read(c:Cell) = c.a
            @NoAlloc @NoThrow fun use(n:Int) = read(Cell(A(1,n))).y
        """)
        reject("$leaf\ndata class Cell(@Inline val a:A)\nfun bad(x:Cell) { x.a.y=0 }","val field")
    }

    @Test fun growingChainsAreIndependentOfOrdinaryInstantiationCounts() {
        val types = """
            @ValueInterface interface P
            data class V(val n:Int):P
            data class Wrap<T:P>(val item:T):P
        """.trimIndent()
        accept("$types\ndata class Chain<T:P>(val next:Ref<Chain<T>>?)\nfun f(x:Chain<Wrap<Wrap<V>>>)=1")
        accept("""
            $types
            data class Chain<T:P>(val first:Ref<Chain<Wrap<V>>>?,val second:Ref<Chain<Wrap<Wrap<V>>>>?)
            fun test(x:Chain<V>)=1
        """)
        reject("$types\ndata class Chain<T:P>(val next:Ref<Chain<Wrap<T>>>?)\nfun f(x:Chain<V>)=1",
            "unbounded generic record expansion","Chain")
        reject("$types\nfun <T:P> f(t:T):Int=f(Wrap(t))\nfun use(n:Int)=f(V(n))", "unbounded generic function expansion")
    }

    @Test fun layoutMetadataSurvivesModuleCache(@TempDir dir:File) {
        val lib = SourceInput("lib/P.kt","package lib\nimport kzig.*\n$values\n@MustAuto data class Packet<@MaxSize(16) T:Payload>(@Inline(1) val p:T,val tag:Int)", "lib")
        val app = SourceInput("App.kt","import kzig.*\nimport lib.*\n@CExport fun test(n:Int) = Packet(A(1,n),2).p.mask+Packet(B(2,3),n).tag")
        val r = CompilationRequest(listOf(lib,app), CompilerOptions(emitIndex=true, dumpLayout=true, cacheDirectory=dir.absolutePath), mapOf("main" to setOf("lib")))
        val first = compiler.compile(r)
        val hot = compiler.compile(r)
        assertTrue(first.success,first.diagnostics.toString())
        assertTrue(hot.success,hot.diagnostics.toString())
        assertEquals(first.outputs,hot.outputs)
        assertTrue(hot.cacheEvents.any { "hit:" in it },hot.cacheEvents.toString())
        assertContains(hot.dumps.getValue("layout"),"lib.Packet<lib.A> value adaptive size=16")
        val extra = lib.copy(content=lib.content+"\n@CStruct data class Wire(val a:A)")
        val changed = r.copy(sources=listOf(extra,app))
        val fresh = compiler.compile(changed)
        val rechecked = compiler.compile(changed)
        assertTrue(fresh.success && rechecked.success)
        assertEquals(fresh.outputs,rechecked.outputs)
        assertContains(rechecked.dumps.getValue("layout"),"@CStruct lib.Wire.a")
        assertTrue(rechecked.cacheEvents.any { "fallback:" in it || "hit:" in it })
    }
}
