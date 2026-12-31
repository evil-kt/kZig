package org.kzig.driver

import com.google.gson.JsonParser
import java.io.File
import kotlin.test.*
import org.kzig.core.*

class ObjectModelTest : ConstraintTestSupport() {
    @Test fun oneWordSlotsAndObjectLayoutAreReportedSeparately() {
        val source = File(System.getProperty("kzig.testData"), "inputs/ObjectModel.kt").readText()
        val result = compiler.compile(CompilationRequest(listOf(SourceInput("ObjectModel.kt", source)),
            CompilerOptions(dumpLayout=true, emitIndex=true, emitHeader=true)))
        assertTrue(result.success, result.diagnostics.toString())
        val index = JsonParser.parseString(result.outputs.single { it.name.endsWith(".json") }.content).asJsonObject
        val records = index["records"].asJsonArray.associate { it.asJsonObject["name"].asString to it.asJsonObject }
        val ids = index["runtimeTypes"].asJsonArray.associate { it.asJsonObject["type"].asString to it.asJsonObject["id"].asInt }
        assertEquals(ids.size, ids.values.toSet().size)
        assertFalse(0 in ids.values)
        for (key in listOf("Generic<kotlin.Any>", "Concrete", "Viewed", "Erased")) {
            val entry = records.getValue("objectmodel.$key")
            assertEquals(8, entry["size"].asInt)
            assertEquals("[0]", entry["scan"].toString())
            assertFalse(entry.has("objectLayout"))
        }
        val owner = records.getValue("objectmodel.Owner")["objectLayout"].asJsonObject
        assertEquals(4, owner["headerSize"].asInt)
        assertEquals(8, owner["payloadOffset"].asInt)
        assertEquals(16, owner["size"].asInt)
        assertEquals("[8]", owner["scan"].toString())
        for (key in listOf("First", "Second")) {
            val record = records.getValue("objectmodel.$key")["objectLayout"].asJsonObject
            assertEquals(ids["objectmodel.$key"], record["typeId"].asInt)
            assertEquals(8, record["size"].asInt)
            assertEquals(4, record["payloadOffset"].asInt)
        }
        assertContains(result.dumps.getValue("layout"),"objectSize=16 objectAlign=8 objectScan=[8]")
        assertFalse("kzt_Header" in result.outputs.single { it.name.endsWith(".h") }.content)
    }

    @Test fun sharedHeaderReadsRequireAccessEvenIfTheMethodIgnoresItsReceiver() {
        val data = """
            interface Shape { fun fixed():Int }
            class A(val n:Int):Shape { override fun fixed() = 1 }
            class B(val n:Int):Shape { override fun fixed() = 2 }
        """.trimIndent()
        for ((operation,reason) in listOf(
            "fun check(a:Any) = if (a is A) 1 else 0" to "read object type",
            "fun check(a:Any) = (a as A).n" to "unbox",
            "fun check(a:Shape) = a.fixed()" to "virtual dispatch",
            "fun check(a:Any) = a.hashCode()" to "hashCode",
            "fun check(a:Any) = if(a == A(1)) 1 else 0" to "equals",
        )) {
            val base = "$data\n@NoShared $operation"
            accept("$base\n@CExport fun run(n:Int) = check(A(n))")
            reject("$base\n@CExport fun run(n:Int) = check(GlobalMemory { A(n) })", "@NoShared", "GLOBAL", reason)
        }
        accept("""
            $data
            @NoShared fun pass(a:A):Any = a
            @NoShared fun nonNull(a:Any?):Boolean = a != null
            @CExport fun test(n:Int) = nonNull(GlobalMemory { A(n) })
            @CExport fun run(n:Int) = (pass(GlobalMemory { A(n) }) as A).n
        """)
    }

    @Test fun strictRegionsRejectTransitiveTypeTestsOnExternalHandles() {
        val data = """
            class Item(val n:Int)
            fun check(x:Any):Boolean = x is Item
        """.trimIndent()
        reject("""
            $data
            @CExport fun test(n:Int):Boolean {
                val x:Any = Item(n)
                return arena(strict=true) { check(x) }
            }
        ""","strict arena")
        accept("$data\n@CExport fun test(n:Int) = arena(strict=true) { check(Item(n)) }",
            Profile(gc=false, threads=false))
    }

    @Test fun recoveryOnlyElidesProvenImplicitReferenceChecks() {
        val data = """
            interface Entity
            class Player(val n:Int) : Entity
            class Team(val n:Int) : Entity
            data class Holder<T:Entity>(val member:T)
            @NoThrow fun read(h:Holder<Player>) = h.member.n
        """.trimIndent()
        val single = accept("$data\n@CExport fun api(n:Int) = read(Holder(Player(n)))")
        val zig = single.outputs.first().content
        val function = zig.substringAfter("fn kz_read__").substringBefore("\n    }")
        assertContains(function, ".ref")
        assertFalse("typeId()" in function)
        assertFalse("kzt_Result" in function)
        reject("""
            $data
            @CExport fun api(n:Int) = read(Holder(Player(n))) + Holder(Team(n)).member.n
        ""","@NoThrow","ClassCastException")
        reject("""
            class Player(val n:Int)
            @NoThrow fun read(x:Any) = (x as Player).n
            @CExport fun run(n:Int)=read(Player(n))
        ""","ClassCastException")
        accept("""
            class Player(val n:Int)
            fun <@AllowAnyBound T> identity(x:T):T=x
            @NoThrow @NoAlloc fun pass(x:Player):Player=identity(x)
            @CExport fun run(n:Int)=pass(Player(n)).n
        """)
    }

    @Test fun headerElisionIsOptInAndConsistentAcrossAllUses() {
        val source = """
            class Item(var n:Int)
            @CExport fun local(n:Int):Int { val item=Item(n); item.n++; return item.n }
        """.trimIndent()
        val optimized = Profile(optimizeTemporaries=true)
        fun headerSize(input: String, mode: Profile): Int {
            val output = accept(input, mode).outputs.last().content
            val record = JsonParser.parseString(output).asJsonObject["records"].asJsonArray.single().asJsonObject
            return record["objectLayout"].asJsonObject["headerSize"].asInt
        }
        assertEquals(4, headerSize(source, Profile()))
        assertEquals(0, headerSize(source, optimized.copy(gc=false, runtime=false, exceptions=false)))
        assertEquals(4, headerSize(source, optimized.copy(gcStress=true)))
        val other = "@CExport fun viaAny(n:Int) = arena { val obj:Any=Item(n); (obj as Item).n }"
        assertEquals(4, headerSize("$source\n$other", optimized))
    }

    @Test fun valuesStillRequireBoxingAndCannotExposeErasedCFields() {
        reject("data class Item(val n:Int)\n@NoAlloc fun box(x:Item):Any=x","@NoAlloc","box")
        reject("@CStruct data class Wire(val field:Any)\n@CExport fun test(n:Int)=n","erased value in C layout")
        val result = accept("""
            @CStruct data class Data(val n:Long)
            class Cell(val value:Data)
            @NoAlloc @NoThrow fun widen(x:Cell):Any = x
            @CExport fun check(n:Long) = (widen(Cell(Data(n))) as Cell).value.n
        """)
        val records = JsonParser.parseString(result.outputs.last().content).asJsonObject["records"].asJsonArray
        assertEquals(8, records[0].asJsonObject["size"].asInt)
        assertFalse(records[0].asJsonObject.has("objectLayout"))
        assertEquals(8,records[1].asJsonObject["objectLayout"].asJsonObject["payloadOffset"].asInt)
        assertEquals(16,records[1].asJsonObject["objectLayout"].asJsonObject["size"].asInt)
    }
}
