@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.expressions.IrCall
import org.kzig.ir.*

internal fun Body.atomic(node: IrCall): Expression {
    fun unsupported(): Nothing = source.fail(node, "unsupported atomic operation ${node.symbol.owner.name}")
    val raw = node.arguments.firstOrNull() ?: unsupported()
    val receiver = expression(raw)
    val kind = (receiver.type as? RecordType)?.atomic ?: unsupported()
    val name = node.symbol.owner.name.asString()
    val op = when (name) {
        "load" -> AtomicOp.LOAD
        "store" -> AtomicOp.STORE
        "exchange" -> AtomicOp.EXCHANGE
        "compareAndSet" -> AtomicOp.COMPARE_SET
        "compareAndExchange" -> AtomicOp.COMPARE_EXCHANGE
        "fetchAndIncrement", "fetchAndDecrement", "fetchAndAdd" -> AtomicOp.FETCH_ADD
        "incrementAndFetch", "decrementAndFetch", "addAndFetch" -> AtomicOp.ADD_FETCH
        "plusAssign" -> AtomicOp.PLUS_ASSIGN
        "minusAssign" -> AtomicOp.MINUS_ASSIGN
        else -> unsupported()
    }
    if (op != AtomicOp.LOAD && receiver.restricted()) source.fail(node, "cannot update a read-only atomic value")
    val args = node.arguments.drop(1).map { expression(it ?: unsupported()) }.toMutableList()
    if (args.isEmpty() && op in setOf(AtomicOp.ADD_FETCH, AtomicOp.FETCH_ADD)) {
        val step = if (name.contains("Decrement", ignoreCase = true)) -1 else 1
        args += if (kind == AtomicKind.LONG) Literal(step.toLong(), Scalar.LONG) else IntegerLiteral(step)
    }
    if (op.operands != args.size || args.any { it.type != kind.scalar } ||
        op.result(kind) != types.resolve(node.type, source, node)) unsupported()
    return AtomicAccess(op, receiver, args, kind, source.at(node))
}
