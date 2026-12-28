package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function
import kotlin.random.Random
import kotlin.test.*

class ProgramAnalysisTest {
    private val at = SourceInput("Test.kt", "").span(0)

    @Test fun scalarLayoutsAreAlignedNonOverlappingAndNeverLargerWhenReordered() {
        val random = Random(0x4B5A49)
        repeat(250) { sample ->
            val record = RecordType("R$sample", "R$sample", false, true, at, false)
            val scalars = Scalar.entries.filter { it.bytes > 0 }
            var expected = 0
            var widest = 1
            repeat(random.nextInt(1, 24)) { index ->
                val scalar = scalars.random(random)
                record.fields += Field("field$index", scalar, false, at)
                val width = scalar.bytes
                widest = maxOf(widest, width)
                expected = (expected + width - 1) / width * width + width
            }
            expected = (expected + widest - 1) / widest * widest
            val result = LayoutPlanner().plan(listOf(record), false).single().layout
            assertTrue(result.size <= expected)
            assertEquals(0, result.size % widest)
            assertTrue(result.scan.isEmpty())
            val bytes = BooleanArray(result.size)
            for ((field, offset) in result.offsets) {
                val width = (field.type as Scalar).bytes
                assertEquals(0, offset % width)
                for (i in 0 until width) {
                    assertFalse(bytes[offset + i])
                    bytes[offset + i] = true
                }
            }
        }
    }

    @Test fun effectsConvergeAcrossRecursiveCycle() {
        val slots = List(80) { Slot("ref", RefType(Scalar.INT, RefKind.REF)) }
        val functions = slots.mapIndexed { i, arg ->
            val next = "f${(i + 1) % slots.size}"
            val body = buildList {
                add(Evaluate(Call(next, listOf(Read(arg)), Scalar.UNIT, at)))
                if (i == 70) add(SetRef(Read(arg), IntegerLiteral(1), at))
            }
            Function("f$i", Linkage.INTERNAL, listOf(arg), Scalar.UNIT, at, body, calls = setOf(next))
        }
        val program = analyze(Program(functions), CompilerOptions())
        assertEquals(80, program.effects.size)
        for (effect in program.effects.values) {
            assertEquals(setOf(0), effect.writes)
            assertEquals(Escape.NONE, effect.escape)
            assertFalse(effect.unknown)
        }
    }

    @Test fun allReferencesInInlineValuesHaveOffsets() {
        val target = RecordType("C", "C", true, false, at, false)
        val inner = RecordType("I", "I", false, true, at, false)
        val outer = RecordType("O", "O", false, true, at, false)
        inner.fields += Field("object", target, false, at)
        inner.fields += Field("n", Scalar.INT, false, at)
        outer.fields += Field("left", inner, false, at)
        outer.fields += Field("right", inner, false, at)
        outer.fields += Field("last", target, false, at)
        LayoutPlanner().plan(listOf(outer, inner, target), false)
        assertEquals(listOf(0, 16, 32), outer.layout.scan)
    }
}
