package org.kzig.analysis

import org.kzig.ir.*

/** Evaluation-order traversal for analyses which do not transform the tree. */
internal open class Walker {
    open fun statements(body: List<Statement>) = body.forEach(::statement)

    open fun statement(s: Statement) {
        when (s) {
            is StartTask -> {
                s.plan.phases.forEach(::statements)
                expression(s.plan.result)
                statements(s.plan.cleanup)
            }
            is Let -> s.initializer?.let(::expression)
            is Assign -> expression(s.value)
            is SetField -> { expression(s.receiver); expression(s.value) }
            is SetRef -> { expression(s.reference); expression(s.value) }
            is Branch -> s.arms.forEach { (test, body) -> expression(test); statements(body) }
            is Loop -> { expression(s.condition); statements(s.body) }
            is IntRangeLoop -> { expression(s.first); expression(s.last); statements(s.body) }
            is Jump -> Unit
            is Evaluate -> expression(s.value)
            is Return -> expression(s.value)
        }
    }

    open fun expression(e: Expression) {
        when (e) {
            is EmptyBox, is Literal, is IntTable, is IntegerLiteral, is BooleanLiteral, is Read, UnitValue -> Unit
            is NewException -> {
                e.message?.let(::expression)
                e.format?.values?.forEach(::expression)
                e.cause?.let { expression(it.value) }
            }
            is ExceptionCause -> expression(e.throwable)
            is ExceptionView -> expression(e.throwable)
            is ExceptionName -> expression(e.throwable)
            is ExceptionMessage -> expression(e.throwable)
            is Print -> expression(e.text)
            is MonotonicNanos -> Unit
            is Shared -> e.argument?.let(::expression)
            is StepTask, is LocalGc, is ReadLine, NullRef -> Unit
            is ParallelInt -> { expression(e.count); e.captures.forEach(::expression) }
            is Synchronized -> { expression(e.lock); expression(e.body) }
            is AtomicAccess -> { expression(e.receiver); e.operands.forEach(::expression) }
            is MakeOptional -> e.value?.let { expression(it) }
            is RequirePresent -> expression(e.value)
            is Address -> expression(e.storage)
            is Deref -> expression(e.reference)
            is ReadOnly -> expression(e.reference)
            is GetField -> expression(e.receiver)
            is Construct -> e.values.forEach(::expression)
            is Copy -> { expression(e.receiver); e.values.filterNotNull().forEach(::expression) }
            is Hash -> expression(e.value)
            is Convert -> expression(e.value)
            is Equal -> { expression(e.left); expression(e.right) }
            is Binary -> { expression(e.left); expression(e.right) }
            is Unary -> expression(e.value)
            is MachineCall -> e.args.forEach(::expression)
            is Projected -> e.args.forEach(::expression)
            is Choice -> e.arms.forEach { (test, then) -> expression(test); expression(then) }
            is Block -> { statements(e.statements); expression(e.value) }
            is Exit -> statement(e.statement)
            is Call -> e.arguments.forEach(::expression)
            is VirtualCall -> e.args.forEach(::expression)
            is TypeTest -> expression(e.value)
            is Pack -> expression(e.value)
            is Unpack -> expression(e.value)
            is SequenceCall -> e.args.forEach(::expression)
            is ListView -> expression(e.original)
            is NewSequence -> {
                expression(e.size)
                e.elements?.forEach(::expression)
                e.initializer?.let(::expression)
            }
            is Region -> {
                e.buffer?.let(::expression)
                e.snapshot?.let { expression(it.source) }
                expression(e.body)
                e.complete?.let(::expression)
            }
            is Manual -> expression(e.argument)
            is Try -> { expression(e.body); e.handlers.forEach { expression(it.body) }; statements(e.cleanup) }
            is Raise -> expression(e.throwable)
            is TextCall -> e.args.forEach(::expression)
        }
    }
}
