package org.kzig.analysis

import org.kzig.ir.*
import org.kzig.ir.Function

/**
 * Two optional, independently testable optimizations. A stack candidate is a
 * direct local whose only uses are field loads and stores. A whole invocation
 * may use a temporary arena only when neither aliases nor cleanup can escape it.
 */
internal class Placement(private val program: Program) {
    fun optimize(): Program {
        val called = program.functions.flatMapTo(mutableSetOf()) { it.calls }
        val optimized = program.functions.map { fn ->
            if (fn.linkage != Linkage.EXPORT || fn.symbol in called || fn.result !is Scalar ||
                fn.parameters.any { it.type.tracked() } || fn.symbol !in program.allocatorUsers
            ) return@map fn
            val effects = program.effects.getValue(fn.symbol)
            if (effects.escape != Escape.NONE || effects.freshResult || effects.writes.isNotEmpty() ||
                effects.publishes.isNotEmpty() || effects.mayShare || effects.maySuspend || effects.unknown ||
                effects.promoted.isNotEmpty()
            ) return@map fn
            // Restrict the first version to leaf bodies: a callee may perform
            // hidden cleanup even if it does not retain a reference.
            if (fn.calls.isNotEmpty()) return@map fn
            Candidate(fn).plan()
        }
        return program.copy(functions = optimized)
    }

    private class Candidate(private val fn: Function) : Walker() {
        private val candidates = linkedMapOf<Slot, Construct>()
        private val aliases = mutableMapOf<Slot, Slot>()
        private val escaped = mutableSetOf<Slot>()
        private var allocations = 0
        private var barrier = false

        fun plan(): Function {
            statements(fn.body)
            if (barrier) return fn
            val slots = candidates.filterKeys { it !in escaped }
            for ((slot, allocation) in slots) {
                allocation.stack = true
                slot.stack = true
            }
            val temp = allocations > slots.size
            return fn.copy(allocates = temp, temporary = temp, stackSlots = slots.keys.map { it.name })
        }

        override fun statement(s: Statement) {
            if (s is StartTask) barrier = true
            if (s is Let) {
                val value = s.initializer
                if (value is Read && !s.slot.mutable && !s.slot.addressTaken) {
                    aliases[s.slot] = aliases[value.slot] ?: value.slot
                    return
                }
                if (value is Construct && value.type.identity && value.type.layout.scan.isEmpty() &&
                    s.slot.read && !s.slot.addressTaken && !s.slot.written && !s.slot.promoted
                ) candidates[s.slot] = value
            }
            if (s is SetField && s.receiver is Read) {
                expression(s.value)
                return
            }
            super.statement(s)
        }

        override fun expression(e: Expression) {
            when (e) {
                is Region, is Manual, is LocalGc, is Shared, is Synchronized, is ParallelInt, is ReadLine, is Raise, is Try, is Address, is VirtualCall -> barrier = true
                is Projected -> if (e.op == ZigOp.CLOSURE || e.type.zigClosure()) barrier = true
                is Read -> escaped += aliases[e.slot] ?: e.slot
                is GetField -> if (e.receiver is Read) return
                is Construct -> if (e.type.identity) allocations++
                is Copy -> if (e.type.identity) allocations++
                is Pack -> if (!e.value.type.byReference) allocations++
                is NewSequence, is ListView -> allocations++
                is TextCall -> if (e.op.allocates) allocations++
                is SequenceCall -> if (e.op in setOf(SequenceOp.COPY, SequenceOp.REVERSE)) allocations++
                else -> Unit
            }
            super.expression(e)
        }
    }
}
