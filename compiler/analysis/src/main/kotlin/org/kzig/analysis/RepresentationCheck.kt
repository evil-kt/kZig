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
    private val origins = mutableMapOf<Field, MutableSet<KType?>>()
    private val recoveries = mutableListOf<Pair<Function, Unpack>>()

    fun run(): Program {
        for (fn in program.functions) Checker(fn).statements(fn.body)
        val checked = mutableSetOf<String>()
        for ((fn, cast) in recoveries) {
            cast.provenReference = sourceType(cast.value) == cast.target
            if (!cast.provenReference) checked += fn.symbol
        }
        if (checked.isEmpty()) return program
        return program.copy(functions = program.functions.map {
            if (it.symbol in checked) it.copy(mayFail = true) else it
        })
    }

    /** Only exact producers are evidence. A mixed field, a mutable slot, an
     * unchecked source or a nontrivial callee keeps the checked conversion.
     * Explicit 'as' and 'as?' never enter this path. */
    private fun sourceType(value: Expression): KType? = when (value) {
        is Pack -> value.value.type
        is GetField -> origins[value.field]?.singleOrNull()
        is Call -> {
            val target = targets.getValue(value.symbol)
            val returned = (target.body.singleOrNull() as? Return)?.value as? Read
            val index = target.parameters.indexOfFirst { it == returned?.slot }
            if (index >= 0) sourceType(value.arguments[index]) else null
        }
        else -> null
    }

    private fun observe(field: Field, value: Expression) {
        if (field.type is DynamicType && !field.mutable) {
            origins.getOrPut(field) { mutableSetOf() }.add((value as? Pack)?.value?.type)
        }
    }

    private inner class Checker(val function: Function) : Walker() {
        private var site = function.location
        private val directBorrows = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Expression, Boolean>())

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
            if (input is OptionalType && target is OptionalType) {
                val child = input.payload
                val parent = target.payload
                if (child is ExceptionType && parent is ExceptionType && child.extends(parent)) return
            }
            if (input is SequenceType && target is SequenceType) {
                val compatible = input.kind == target.kind || target.kind == SequenceKind.LIST ||
                    input.kind == SequenceKind.ARRAY_LIST && target.kind == SequenceKind.MUTABLE_LIST
                if (compatible && (input.element == target.element ||
                        input.element is DynamicType && target.element is DynamicType)) return
            }
            invalid(at, operation, "incompatible target representations ${input.name} and ${target.name}, convert the value explicitly")
        }

        private fun call(symbol: String, args: List<Expression>, at: SourceSpan, virtual: Boolean = false,
                         logical: LogicalFunction? = null) {
            val fn = targets[symbol] ?: invalid(at, "call", "unresolved target $symbol")
            if (fn.parameters.size != args.size) invalid(at, symbol, "incorrect argument count")
            for ((i, param) in fn.parameters.withIndex()) {
                if (!virtual || i > 0) assign(logical?.parameters?.get(i)?.type ?: param.type, args[i], at, "$symbol argument ${param.name}")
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
                    observe(s.field, s.value)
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
                        observe(field, value)
                        assign(field.type, value, e.location, "initialize ${e.type}.${field.name}")
                    }
                }
                is GetField -> if ((e.receiver.type as? RecordType)?.fields?.contains(e.field) != true) {
                    invalid(site, "field read", "receiver does not own ${e.field.name}")
                }
                is Copy -> {
                    if (e.type.fields.size != e.values.size) invalid(site, "copy", "incomplete fields")
                    e.values.forEachIndexed { i, value -> if (value != null) {
                        observe(e.type.fields[i], value)
                        assign(e.type.fields[i].type, value, site, "copy")
                    } }
                }
                is Unpack -> if (e.implicitReference) recoveries += function to e
                is Projected -> if (e.op == ZigOp.INVOKE && (e.type is Scalar || (e.type as? ZigNative)?.hasAddress == false)) {
                    directBorrows.add(e.args.first())
                } else if (e.op == ZigOp.CALLBACK && e.args.isNotEmpty()) {
                    if (e !in directBorrows) invalid(e.location, "Zig callback",
                        "a capturing closure must be used in a synchronous Zig call with a non-borrowing result")
                } else if (e.op == ZigOp.BORROW || e.op == ZigOp.BORROW_SLICE) {
                    if (e !in directBorrows) invalid(e.location, "Zig borrow",
                        "a pointer borrowed from Kotlin must be passed directly to a synchronous Zig call with a scalar result")
                }
                is Call -> {
                    if (e.zig?.projected == true && (e.type is Scalar || (e.type as? ZigNative)?.hasAddress == false))
                        directBorrows.addAll(e.arguments)
                    call(e.symbol, e.arguments, e.location, logical = e.logical)
                }
                is VirtualCall -> e.targets.values.forEach { call(it, e.args, e.location, virtual = true) }
                is Address -> when {
                    e.storage.projected() ->
                        invalid(e.location, "borrow", "@Inline projection has no address, borrow a stored field or copy into a variable first")
                    !e.storage.stable() || e.storage.type != e.type.value ->
                        invalid(e.location, "borrow", "target has no compatible address")
                    else -> Unit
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
