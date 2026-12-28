@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.FqName
import org.kzig.core.*
import org.kzig.ir.*

/** A closed enum is represented by a distinct one-word type. All constants
 * have a stable ordinal and no C representation is inferred from that fact. */
internal fun enumShape(klass: IrClass, source: SourceInput, names: MutableSet<String>): RecordType {
    val entries = klass.declarations.filterIsInstance<IrEnumEntry>()
    val unsupported = klass.declarations.any { member ->
        when (member) {
            is IrEnumEntry -> member.correspondingClass != null
            is IrConstructor -> member.parameters.isNotEmpty() || !member.isPrimary
            is IrSimpleFunction -> !member.isFakeOverride && member.origin != IrDeclarationOrigin.ENUM_CLASS_SPECIAL_MEMBER
            is IrProperty -> !member.isFakeOverride && member.origin != IrDeclarationOrigin.ENUM_CLASS_SPECIAL_MEMBER
            else -> true
        }
    }
    if (unsupported || entries.isEmpty() || klass.superTypes.size != 1) {
        source.fail(klass, "only enums with named constants and no custom members are supported")
    }
    if (klass.hasAnnotation(FqName("kzig.CStruct"))) source.fail(klass, "enum has no C layout, pass an explicit integer")
    val fq = klass.fqNameWhenAvailable!!.asString()
    val at = source.at(klass)
    return RecordType(unique("K_" + fq.replace('.', '_'), names), fq, false, false, at, false,
        enumNames = entries.map { it.name.asString() }).also { it.fields += Field("ordinal", Scalar.INT, false, at) }
}

private fun RecordType.constant(index: Int, at: SourceSpan) = Construct(this, listOf(IntegerLiteral(index)), at)

internal fun Body.enumValue(node: IrGetEnumValue): Expression {
    val type = types.resolve(node.type, source, node) as? RecordType ?: source.fail(node, "unavailable enum")
    val ordinal = type.enumNames.indexOf(node.symbol.owner.name.asString())
    if (ordinal < 0) source.fail(node, "unknown enum constant")
    return type.constant(ordinal, source.at(node))
}

internal fun Body.enumText(type: RecordType, value: Expression, at: SourceSpan): Expression {
    types.usesText = true
    val slot = Slot(unique("kzc_enum", names), type, source = at).also { it.read = true }
    val ordinal = GetField(type.fields.single(), Read(slot))
    val arms = type.enumNames.mapIndexed { i, name ->
        val test = if (i == type.enumNames.lastIndex) BooleanLiteral(true)
            else Binary(Operator.EQ, ordinal, IntegerLiteral(i), Scalar.BOOL)
        test to Literal(name, TextType)
    }
    slot.read = arms.size > 1
    return Block(listOf(Let(slot, value)), Choice(arms, TextType))
}

internal fun Body.enumCall(node: IrCall, fq: String?): Expression? {
    val owner = node.symbol.owner
    val at = source.at(node)
    if (fq == "kotlin.internal.throwNoWhenBranchMatchedException") {
        mayFail = true
        return Raise(NewException(ThrowableTypes.noWhen, null), at)
    }
    val type = if (fq == "kotlin.enumValues" || fq == "kotlin.enumValueOf" || fq == "kotlin.enums.enumEntries") {
        node.typeArguments.singleOrNull()?.let { types.resolve(it, source, node) as? RecordType }
    } else types.enums[owner.parent]
    if (type == null || !type.enumeration) return null
    types.checkDeclaration(owner.parent as? IrClass ?: node.symbol.owner, at, owner.name.asString())
    val args = node.arguments.map { expression(it ?: source.fail(node, "missing enum operand")) }
    val ordinal = type.fields.single()
    return when (owner.name.asString()) {
        "<get-ordinal>", "hashCode" -> GetField(ordinal, args.single())
        "<get-name>", "toString" -> enumText(type, args.single(), at)
        "compareTo" -> Binary(Operator.SUBTRACT, GetField(ordinal, args.first()), GetField(ordinal, args.last()), Scalar.INT)
        "equals" -> if (args.size == 2 && args[1].type == type) Equal(args[0], args[1], false)
            else source.fail(node, "enum equality requires matching enum types")
        "values", "enumValues", "<get-entries>", "enumEntries" -> {
            val collection = types.resolve(node.type, source, node) as? SequenceType
                ?: source.fail(node, "expected enum entries or a fixed array")
            allocates = true
            NewSequence(collection, IntegerLiteral(type.enumNames.size), at,
                elements = type.enumNames.indices.map { type.constant(it, at) })
        }
        "valueOf", "enumValueOf" -> {
            mayFail = true
            types.usesText = true
            val key = Slot(unique("kzc_enum_key", names), TextType, source = at).also { it.read = true }
            val arms = type.enumNames.mapIndexed { i, name ->
                Equal(Read(key), Literal(name, TextType), false) to type.constant(i, at)
            } + (BooleanLiteral(true) to Raise(NewException(ThrowableTypes.argument, null), at))
            Block(listOf(Let(key, args.single())), Choice(arms, type))
        }
        else -> source.fail(node, "unsupported enum operation $fq")
    }
}
