package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function

/**
 * Kotlin assignability does not imply interchangeable storage. Check the
 * lowering boundary before any pass uses an offset or selects a root scanner.
 */
internal class RepresentationCheck(private val program: Program) {
    private val targets = program.functions.associateBy { it.symbol }

    fun run() {
        for (fn in program.functions) Checker(fn).statements(fn.body)
    }

    private inner class Checker(val function: Function) : Walker() {
        private var site = function.location

        private fun invalid(at: SourceSpan, operation: String, reason: String): Nothing =
            throw CompilationError(Diagnostic(Stage.IR, "$operation: $reason", at))

        private fun assign(target: KType, value: Expression, at: SourceSpan, operation: String) {
            val input = value.type
            if (input == target || input == Scalar.NEVER) return
            if (input is RefType && input.value == Scalar.UNIT &&
                (target is RefType || target is RecordType && target.identity)) return
            if (input is RefType && target is RefType && input.value == target.value) return
            if (input is DynamicType && target is DynamicType) return
            if (input is ExceptionType && target is ExceptionType && input.extends(target)) return
            if (input is SequenceType && target is SequenceType) {
                val compatible = input.kind == target.kind || target.kind == SequenceKind.LIST ||
                    input.kind == SequenceKind.ARRAY_LIST && target.kind == SequenceKind.MUTABLE_LIST
                if (compatible && (input.element == target.element ||
                        input.element is DynamicType && target.element is DynamicType)) return
            }
            invalid(at, operation, "incompatible target representations ${input.name} and ${target.name}, convert the value explicitly")
        }

        private fun call(symbol: String, args: List<Expression>, at: SourceSpan, virtual: Boolean = false) {
            val fn = targets[symbol] ?: invalid(at, "call", "unresolved target $symbol")
            if (fn.parameters.size != args.size) invalid(at, symbol, "incorrect argument count")
            for ((i, param) in fn.parameters.withIndex()) {
                if (!virtual || i > 0) assign(param.type, args[i], at, "$symbol argument ${param.name}")
            }
        }

        override fun statement(s: Statement) {
            val previous = site
            when (s) {
                is StartTask -> assign(Scalar.INT, s.plan.result, s.plan.location, "task result")
                is Let -> {
                    site = s.slot.source ?: site
                    s.initializer?.let { assign(s.slot.type, it, site, "initializer of ${s.slot.name}") }
                }
                is Assign -> {
                    site = s.location
                    assign(s.slot.type, s.value, site, "assignment to ${s.slot.name}")
                }
                is Return -> {
                    site = s.location
                    assign(function.result, s.value, site, "return from ${function.symbol}")
                }
                is SetField -> {
                    site = s.location
                    if ((s.receiver.type as? RecordType)?.fields?.contains(s.field) != true) {
                        invalid(site, "property write", "receiver does not own ${s.field.name}")
                    }
                    assign(s.field.type, s.value, site, "field ${s.field.name}")
                }
                is SetRef -> {
                    site = s.location
                    val target = (s.reference.type as? RefType)?.value ?: invalid(site, "Ref write", "missing location")
                    assign(target, s.value, site, "Ref write")
                }
                is IntRangeLoop -> {
                    assign(Scalar.INT, s.first, site, "loop start")
                    assign(Scalar.INT, s.last, site, "loop end")
                }
                is Branch -> s.arms.forEach { assign(Scalar.BOOL, it.first, site, "branch condition") }
                is Loop -> assign(Scalar.BOOL, s.condition, site, "loop condition")
                is Evaluate, is Jump -> Unit
            }
            super.statement(s)
            site = previous
        }

        override fun expression(e: Expression) {
            when (e) {
                is Construct -> {
                    if (e.type.fields.size != e.values.size) invalid(e.location, "construct ${e.type}", "incomplete storage")
                    e.type.fields.zip(e.values).forEach { (field, value) ->
                        assign(field.type, value, e.location, "initialize ${e.type}.${field.name}")
                    }
                }
                is GetField -> if ((e.receiver.type as? RecordType)?.fields?.contains(e.field) != true) {
                    invalid(site, "field read", "receiver does not own ${e.field.name}")
                }
                is Copy -> {
                    if (e.type.fields.size != e.values.size) invalid(site, "copy", "incomplete fields")
                    e.values.forEachIndexed { i, value -> value?.let { assign(e.type.fields[i].type, it, site, "copy") } }
                }
                is Call -> call(e.symbol, e.arguments, e.location)
                is VirtualCall -> e.targets.values.forEach { call(it, e.args, e.location, virtual = true) }
                is Address -> if (!e.storage.stable() || e.storage.type != e.type.value) {
                    invalid(e.location, "borrow", "target has no compatible address")
                }
                is Deref -> if ((e.reference.type as? RefType)?.value != e.type) invalid(site, "read", "Ref target differs")
                is Choice -> e.arms.forEach { (condition, value) ->
                    assign(Scalar.BOOL, condition, site, "conditional")
                    assign(e.type, value, site, "conditional result")
                }
                is NewSequence -> {
                    assign(Scalar.INT, e.size, e.location, "sequence size")
                    e.elements?.forEach { assign(e.type.element, it, e.location, "element") }
                    e.initializer?.let { assign(e.type.element, it, e.location, "element initializer") }
                }
                is SequenceCall -> {
                    val receiver = e.args.first().type as? SequenceType ?: invalid(e.location, "collection", "invalid receiver")
                    if (e.op in setOf(SequenceOp.ADD, SequenceOp.SET, SequenceOp.REPLACE)) {
                        assign(receiver.element, e.args.last(), e.location, "element store")
                    }
                    if (e.op in setOf(SequenceOp.GET, SequenceOp.SET, SequenceOp.REPLACE)) {
                        assign(Scalar.INT, e.args[1], e.location, "index")
                    }
                }
                is Region -> {
                    e.snapshot?.let { assign(it.binding.type, it.source, e.location, "snapshot input") }
                    assign(e.type, e.complete ?: e.body, e.location, "scope result")
                }
                is Try -> {
                    assign(e.type, e.body, site, "try result")
                    e.handlers.forEach { assign(e.type, it.body, site, "catch result") }
                }
                is ParallelInt -> {
                    val worker = targets[e.symbol] ?: invalid(e.location, "worker", "missing callback")
                    if (!worker.worker || e.captures.size + 1 != worker.parameters.size) invalid(e.location, "worker", "invalid captures")
                    assign(Scalar.INT, e.count, e.location, "worker count")
                    e.captures.forEachIndexed { i, arg -> assign(worker.parameters[i + 1].type, arg, e.location, "worker capture") }
                }
                is Synchronized -> {
                    if ((e.lock.type as? RecordType)?.identity != true) invalid(e.location, "lock", "identity required")
                    assign(e.type, e.body, e.location, "synchronized result")
                }
                is AtomicAccess -> {
                    if ((e.receiver.type as? RecordType)?.atomic != e.kind || e.operands.size != e.op.operands) {
                        invalid(e.location, "atomic operation", "receiver or argument count")
                    }
                    for (operand in e.operands) assign(e.kind.scalar, operand, e.location, "atomic operand")
                }
                is MakeOptional -> e.value?.let { assign(e.type.payload, it, site, "optional payload") }
                is Convert -> if (e.type !is Scalar || e.value.type !is Scalar) invalid(site, "convert", "expected numbers")
                else -> Unit
            }
            super.expression(e)
        }
    }
}
