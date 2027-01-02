package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*

/** Compute spill locations from actual reads after each suspension. Only
 * immutable captures and target-managed data are eligible in the prototype. */
internal fun checkTasks(program: Program) {
    for (fn in program.functions) for (plan in fn.tasks) {
        fun invalid(reason: String, slot: Slot? = null): Nothing = throw CompilationError(
            Diagnostic(Stage.IR, reason, plan.location, related = listOfNotNull(slot?.source)),
        )
        val seen = mutableSetOf<RecordType>()
        fun forbidden(type: KType): Boolean = when (type) {
            is ZigNative -> true
            is RefType, is DynamicType, is ExceptionType -> true
            is SequenceType -> forbidden(type.element)
            is OptionalType -> forbidden(type.payload)
            is RecordType -> seen.add(type) && type.fields.any { forbidden(it.type) }
            is Scalar -> type == Scalar.UNIT || type == Scalar.NEVER
            TextType -> false
        }
        val defined = mutableMapOf<Slot, Int>()
        var phase = 0
        var cleanup = false
        fun read(slot: Slot) {
            if (slot in plan.outer) {
                if (slot.mutable || slot.written || slot.alias != null || slot.promoted) {
                    invalid("capture '${slot.name}' by an immutable value before starting a task", slot)
                }
                plan.captures.add(slot)
            } else if (defined[slot]?.let { it < phase } == true) {
                plan.spilled.add(slot)
            } else return
            seen.clear()
            if (forbidden(slot.type) || slot.addressTaken || slot.alias != null || slot.promoted) {
                invalid("cannot keep a borrow or erased value '${slot.name}' across suspension", slot)
            }
        }
        val walker = object : Walker() {
            override fun statement(s: Statement) {
                when (s) {
                    is Let -> defined[s.slot] = phase
                    is Assign -> {
                        if (s.slot in plan.outer) invalid("a suspended task cannot assign to a captured variable", s.slot)
                        read(s.slot)
                    }
                    is Return, is StartTask -> invalid("non-local return or nested task")
                    else -> Unit
                }
                super.statement(s)
            }

            override fun expression(e: Expression) {
                when (e) {
                    is Read -> read(e.slot)
                    is Address, is Deref, is Manual, is Shared, is StepTask, is Synchronized, is ParallelInt ->
                        invalid("task frames cannot borrow or publish storage")
                    is Call -> {
                        val effects = program.effects.getValue(e.symbol)
                        if (effects.mayShare || effects.maySuspend || effects.unknown) {
                            invalid("unverified call in task: ${e.symbol}")
                        }
                        if (cleanup && e.symbol in program.throwing) invalid("task cleanup must not throw")
                    }
                    is VirtualCall -> invalid("task dispatch needs a concrete, non-suspending target")
                    else -> Unit
                }
                if (cleanup && (e is Raise || e is Try || e is Construct || e is RequirePresent ||
                        e is SequenceCall || e is NewSequence || e is ListView || e is Print || e is ReadLine || e is Pack ||
                        e is Unpack || e is TextCall || e is Region || e is Copy ||
                        e is Binary && e.op in setOf(Operator.DIVIDE, Operator.REMAINDER))) {
                    invalid("task cleanup must not throw or allocate")
                }
                super.expression(e)
            }
        }
        for ((index, body) in plan.phases.withIndex()) {
            phase = index
            walker.statements(body)
        }
        walker.expression(plan.result)
        phase++
        cleanup = true
        walker.statements(plan.cleanup)
    }
}
