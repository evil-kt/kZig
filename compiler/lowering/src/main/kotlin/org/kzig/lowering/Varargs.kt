package org.kzig.lowering

import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrSpreadElement
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.kzig.ir.*

/** Materialize arguments in the caller's domain. The callee can return the
 * array directly without retaining the caller's spread source. */
internal fun Body.materializeVararg(node: IrVararg): Expression {
    val at = source.at(node)
    val type = types.resolve(node.type, source, node) as? SequenceType
        ?: source.fail(node, "vararg requires array storage")
    allocates = true
    if (node.elements.none { it is IrSpreadElement }) {
        val values = node.elements.map { element ->
            val value = element as? IrExpression ?: source.fail(node, "unsupported vararg element")
            stored(expression(value), type.element, value)
        }
        return NewSequence(type, IntegerLiteral(values.size), at, elements = values)
    }
    // Evaluate all operands once in source order. Keep the sum in a wider
    // type and fail before allocation if the result cannot be an Int array.
    val prefix = mutableListOf<Statement>()
    fun keep(value: Expression): Read {
        val temp = Slot(unique("kzc_vararg", names), value.type, source = at)
        temp.read = true
        temp.readOnly = value.restricted()
        prefix += Let(temp, value)
        return Read(temp)
    }
    val index = Slot(unique("kzc_varargIndex", names), Scalar.INT, source = at).also { it.read = true }
    val arms = mutableListOf<Pair<Expression, Expression>>()
    var length: Expression = Convert(IntegerLiteral(0), Scalar.LONG)
    for (element in node.elements) {
        val item: Expression
        val count: Expression
        when (element) {
            is IrSpreadElement -> {
                val array = keep(expression(element.expression))
                val sourceType = array.type as? SequenceType ?: source.fail(node, "spread requires an array")
                if (sourceType.kind != SequenceKind.ARRAY) source.fail(node, "spread requires an array")
                val offset = Binary(Operator.SUBTRACT, Read(index), Convert(length, Scalar.INT), Scalar.INT)
                val get = SequenceCall(SequenceOp.GET, at, listOf(array, offset), sourceType.element)
                item = stored(get, type.element, element.expression)
                count = SequenceCall(SequenceOp.SIZE, at, listOf(array), Scalar.INT)
            }
            is IrExpression -> {
                item = keep(stored(expression(element), type.element, element))
                count = IntegerLiteral(1)
            }
            else -> source.fail(node, "unsupported vararg element")
        }
        length = keep(Binary(Operator.ADD, length, Convert(count, Scalar.LONG), Scalar.LONG))
        arms += Binary(Operator.LT, Read(index), Convert(length, Scalar.INT), Scalar.BOOL) to item
    }
    mayFail = true
    val large = Binary(Operator.GT, length, Convert(IntegerLiteral(Int.MAX_VALUE), Scalar.LONG), Scalar.BOOL)
    prefix += Branch(listOf(large to listOf(Evaluate(Raise(NewException(ThrowableTypes.memory, null), at)))))
    arms[arms.lastIndex] = BooleanLiteral(true) to arms.last().second
    return Block(prefix, NewSequence(type, Convert(length, Scalar.INT), at, index = index,
        initializer = Choice(arms, type.element)))
}
