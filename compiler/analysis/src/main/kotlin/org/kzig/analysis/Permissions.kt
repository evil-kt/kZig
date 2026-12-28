package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function

/**
 * Once return and retention summaries have converged, propagate authority
 * through calls, aliases, virtual targets and control-flow joins. This
 * complements location checks performed while lowering a single expression.
 */
internal fun checkPermissions(program: Program) {
    val functions = program.functions.associateBy { it.symbol }
    for (function in program.functions) PermissionFlow(program, functions, function).check()
}

private class PermissionFlow(
    val program: Program,
    val targets: Map<String, Function>,
    val fn: Function,
) : Walker() {
    private val narrowed = mutableSetOf<Slot>()
    private var site = fn.location

    fun check() {
        do {
            val previous = narrowed.size
            statements(fn.body)
        } while (narrowed.size != previous)
    }

    private fun carries(type: KType): Boolean = when (type) {
        is Scalar, TextType, is ExceptionType -> false
        is OptionalType -> carries(type.payload)
        else -> type.tracked()
    }

    private fun forwards(symbol: String, args: List<Expression>): Boolean {
        val effect = program.effects.getValue(symbol)
        return (effect.returns + effect.retainedByResult).any { view(args[it]) }
    }

    private fun view(e: Expression): Boolean = when {
        (e.type as? RefType)?.readOnly == true -> true
        else -> when (e) {
            is Read -> e.slot.readOnly || e.slot in narrowed || e.slot.alias?.let(::view) == true
            is MakeOptional -> e.value?.let(::view) == true
            is RequirePresent -> view(e.value)
            is Deref -> view(e.reference)
            is ReadOnly, is IntTable -> true
            is GetField -> view(e.receiver)
            is Address -> view(e.storage)
            is Call -> carries(e.type) && forwards(e.symbol, e.arguments)
            is VirtualCall -> carries(e.type) && e.targets.values.any { forwards(it, e.args) }
            is Pack -> view(e.value)
            is Unpack -> view(e.value)
            is Block -> view(e.value)
            is Region -> view(e.complete ?: e.body)
            is Synchronized -> view(e.body)
            is Choice -> e.arms.any { view(it.second) }
            is Try -> view(e.body) || e.handlers.any { view(it.body) }
            is ListView -> view(e.original)
            is Copy -> e.type.layout.scan.isNotEmpty() && e.values.any { it == null } && view(e.receiver)
            is SequenceCall -> when (e.op) {
                SequenceOp.GET, SequenceOp.REVERSE -> view(e.args.first())
                SequenceOp.COPY -> carries((e.type as SequenceType).element) && view(e.args.first())
                else -> false
            }
            else -> false
        }
    }

    private fun invalid(what: String, at: SourceSpan, related: SourceSpan? = null): Nothing {
        throw CompilationError(Diagnostic(Stage.IR, "read-only view cannot reach $what", at, related = listOfNotNull(related)))
    }

    private fun write(target: Expression, at: SourceSpan) {
        if (view(target)) invalid("a write through this alias", at)
    }

    private fun store(value: Expression, type: KType, at: SourceSpan) {
        if (carries(type) && (type as? RefType)?.readOnly != true && view(value)) invalid("writable storage", at)
    }

    private fun invoke(symbol: String, args: List<Expression>, at: SourceSpan) {
        val effects = program.effects.getValue(symbol)
        val callee = targets.getValue(symbol)
        for (index in effects.writes + effects.releases) {
            if (view(args[index])) invalid("mutable parameter $index of $symbol", at, callee.location)
        }
        for (edge in effects.stores) {
            if ((callee.parameters[edge.source].type as? RefType)?.readOnly != true && view(args[edge.source])) {
                invalid("storage through $symbol", at, callee.location)
            }
        }
    }

    override fun statement(s: Statement) {
        val previous = site
        when (s) {
            is Let -> {
                site = s.slot.source ?: site
                if (carries(s.slot.type) && s.initializer?.let(::view) == true) narrowed.add(s.slot)
            }
            is Assign -> {
                site = s.location
                if (carries(s.slot.type) && view(s.value)) narrowed.add(s.slot)
            }
            is SetRef -> {
                site = s.location
                write(s.reference, site)
                store(s.value, (s.reference.type as RefType).value, site)
            }
            is SetField -> {
                site = s.location
                write(s.receiver, site)
                store(s.value, s.field.type, site)
            }
            is Return -> {
                site = s.location
                store(s.value, fn.result, site)
            }
            else -> Unit
        }
        super.statement(s)
        site = previous
    }

    override fun expression(e: Expression) {
        when (e) {
            is AtomicAccess -> if (e.op != AtomicOp.LOAD) write(e.receiver, e.location)
            is Synchronized -> write(e.lock, e.location)
            is Call -> invoke(e.symbol, e.arguments, e.location)
            is VirtualCall -> e.targets.values.forEach { invoke(it, e.args, e.location) }
            is Pack -> if (view(e.value)) invalid("type erasure", site)
            is Construct -> e.values.forEachIndexed { i, value -> store(value, e.type.fields[i].type, e.location) }
            is Copy -> e.values.forEachIndexed { i, value -> value?.let { store(it, e.type.fields[i].type, site) } }
            is NewSequence -> {
                e.elements?.forEach { store(it, e.type.element, e.location) }
                e.initializer?.let { store(it, e.type.element, e.location) }
            }
            is SequenceCall -> if (e.op in setOf(SequenceOp.SET, SequenceOp.ADD, SequenceOp.REPLACE)) {
                val sequence = e.args.first()
                write(sequence, e.location)
                store(e.args.last(), (sequence.type as SequenceType).element, e.location)
            }
            is Manual -> if (e.op == ManualOp.FREE) write(e.argument, e.location)
            is Shared -> if (e.op == SharedOp.ROOT || e.op == SharedOp.WEAK || e.op == SharedOp.RELEASE) {
                e.argument?.let { write(it, e.location) }
            }
            else -> Unit
        }
        super.expression(e)
    }
}
