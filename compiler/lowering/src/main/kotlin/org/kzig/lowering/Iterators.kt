@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package org.kzig.lowering

import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.kzig.ir.*

internal val iteratorInterfaces = setOf("kotlin.collections.Iterator", "kotlin.collections.ListIterator",
    "kotlin.collections.MutableIterator", "kotlin.collections.MutableListIterator")
internal val primitiveIterators = listOf(Scalar.BOOL, Scalar.BYTE, Scalar.SHORT, Scalar.CHAR, Scalar.INT,
    Scalar.LONG, Scalar.FLOAT, Scalar.DOUBLE).associateBy {
    val name = if (it == Scalar.BOOL) "Boolean" else it.name.lowercase().replaceFirstChar(Char::uppercaseChar)
    "kotlin.collections.${name}Iterator"
}

private fun Body.binding(hint: String, value: Expression, node: IrExpression): Let {
    val slot = Slot(unique("kzc_$hint", names), value.type, source = source.at(node))
    slot.read = true
    slot.readOnly = value.restricted()
    return Let(slot, value)
}

internal fun Body.createIterator(node: IrCall, receiver: IrExpression, type: SequenceType): Expression {
    val iterator = types.resolve(node.type, source, node) as? RecordType
        ?: source.fail(node, "unsupported iterator")
    if (!types.isIterator(iterator) || (iterator.fields.first().type as SequenceType).element != type.element) {
        source.fail(node, "iterator changes element layout")
    }
    allocates = true
    val at = source.at(node)
    val owner = binding("owner", expression(receiver), receiver)
    val start = node.arguments.getOrNull(1)?.let { binding("start", expression(it), it) }
    val list = Read(owner.slot)
    val position = start?.let { Read(it.slot) } ?: IntegerLiteral(0)
    val prefix = mutableListOf<Statement>(owner)
    if (start != null) {
        mayFail = true
        prefix += start
        val size = SequenceCall(SequenceOp.SIZE, at, listOf(list), Scalar.INT)
        val fail = listOf(Evaluate(Raise(NewException(ThrowableTypes.bounds, null), at)))
        prefix += Branch(listOf(
            Binary(Operator.LT, position, IntegerLiteral(0), Scalar.BOOL) to fail,
            Binary(Operator.GT, position, size, Scalar.BOOL) to fail,
        ))
    }
    return Block(prefix, Construct(iterator, listOf(list, position), at))
}

internal fun Body.iteratorAction(node: IrCall, member: String): Expression {
    val raw = node.arguments.firstOrNull() ?: source.fail(node, "missing iterator")
    val self = binding("iterator", expression(raw), raw)
    val type = self.slot.type as? RecordType ?: source.fail(node, "expected a list or array iterator")
    if (!types.isIterator(type)) source.fail(node, "unsupported iterator implementation")
    val at = source.at(node)
    val ref = Read(self.slot)
    val (owner, cursor) = type.fields
    val list = GetField(owner, ref)
    val index = GetField(cursor, ref)
    val previous = Binary(Operator.SUBTRACT, index, IntegerLiteral(1), Scalar.INT)
    val size = SequenceCall(SequenceOp.SIZE, at, listOf(list), Scalar.INT)
    val more = Binary(Operator.LT, index, size, Scalar.BOOL)
    val before = Binary(Operator.GT, index, IntegerLiteral(0), Scalar.BOOL)
    val result = when (member) {
        "hasNext" -> more
        "hasPrevious" -> before
        "nextIndex" -> index
        "previousIndex" -> previous
        "next", "previous", "nextInt", "nextShort", "nextLong", "nextByte", "nextBoolean", "nextDouble",
        "nextFloat", "nextChar" -> {
            if (ref.restricted()) source.fail(node, "cannot advance a read-only iterator")
            mayFail = true
            val back = member == "previous"
            val items = owner.type as SequenceType
            if (items.projectsElements) allocates = true
            val get = SequenceCall(SequenceOp.GET, at, listOf(list, if (back) previous else index), items.element)
            val slot = binding("next", get, node)
            val after = if (back) previous else Binary(Operator.ADD, index, IntegerLiteral(1), Scalar.INT)
            val advance = Block(listOf(slot, SetField(cursor, ref, after, at)), Read(slot.slot))
            Choice(listOf(
                (if (back) before else more) to advance,
                BooleanLiteral(true) to Raise(NewException(ThrowableTypes.noSuchElement, null), at),
            ), items.element)
        }
        else -> source.fail(node, "unsupported iterator operation $member")
    }
    return Block(listOf(self), result)
}

/** List members use Kotlin boxed element equality, even after specializing a float element. */
internal fun Body.listIndex(node: IrCall, receiver: IrExpression, type: SequenceType, member: String): Expression {
    val at = source.at(node)
    val owner = binding("list", expression(receiver), receiver)
    val raw = node.arguments.getOrNull(1) ?: source.fail(node, "missing element")
    val needle = binding("item", adapt(expression(raw), type.element), raw)
    val result = Slot(unique("kzc_found", names), Scalar.INT, mutable = true, source = at)
        .also { it.read = true; it.written = true }
    val position = Slot(unique("kzc_index", names), Scalar.INT, source = at).also { it.read = true }
    val length = SequenceCall(SequenceOp.SIZE, at, listOf(Read(owner.slot)), Scalar.INT)
    val back = member == "lastIndexOf"
    val first = if (back) Binary(Operator.SUBTRACT, length, IntegerLiteral(1), Scalar.INT) else IntegerLiteral(0)
    val end = if (back) IntegerLiteral(0) else length
    val item = SequenceCall(SequenceOp.GET, at, listOf(Read(owner.slot), Read(position)), type.element)
    if (type.projectsElements) allocates = true
    mayFail = true
    val done = listOf(Assign(result, Read(position), at), Jump.BREAK)
    val loop = IntRangeLoop(position, first, end, back, back,
        listOf(Branch(listOf(Equal(Read(needle.slot), item, false) to done))))
    val value = if (member == "contains") Binary(Operator.GE, Read(result), IntegerLiteral(0), Scalar.BOOL)
        else Read(result)
    return Block(listOf(owner, needle, Let(result, IntegerLiteral(-1)), loop), value)
}
