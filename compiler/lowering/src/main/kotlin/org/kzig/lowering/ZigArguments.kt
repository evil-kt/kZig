@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.kzig.core.SourceInput
import org.kzig.core.ZigImport
import org.kzig.core.ZigType
import org.kzig.core.ZigShape
import org.kzig.core.ZigTransfers
import org.kzig.ir.*

internal fun checkZigArgument(type: KType, caller: SourceInput, at: IrElement) {
    if (type is Scalar && type.bytes > 0 || type is RecordType && type.zigDeclaration != null) return
    caller.fail(at, "Zig type argument must be a concrete scalar or imported value type, found ${type.name}")
}

/** A type argument inferred as String or a primitive array uses the same
 * borrow/copy rules as direct slice declarations, including their effects. */
internal fun ZigImport.specialize(types: List<KType>, caller: SourceInput, at: IrElement): ZigImport {
    if (projected) {
        for ((index, type) in types.withIndex()) {
            if (type !is Scalar && type !is ZigNative) caller.fail(at, "expected a native Zig type argument")
            if ((index in lengths) != (type is ZigNative && type.kind == NativeKind.LENGTH))
                caller.fail(at, "Zig length parameter requires an N marker")
        }
        return this
    }
    for (type in types) {
        if (type == TextType) continue
        if (type is SequenceType && type.kind == SequenceKind.ARRAY) {
            checkZigArgument(type.element, caller, at)
            continue
        }
        checkZigArgument(type, caller, at)
    }
    fun concrete(param: ZigType): ZigType {
        val index = param.generic ?: return param
        val type = types[index]
        if (param.shape != ZigShape.VALUE) {
            checkZigArgument(type, caller, at)
            return param
        }
        return when (type) {
            TextType -> param.copy(shape = ZigShape.SLICE, element = "u16", kotlin = "String", readOnly = true)
            is SequenceType -> param.copy(shape = ZigShape.SLICE)
            else -> param
        }
    }
    return copy(parameters = parameters.map(::concrete), result = concrete(result))
}

/** Describe the references a native call can see, including nested pointer
 * fields. Stop at each visited type so recursive pointer graphs terminate. */
private fun references(root: KType, arrayIsReadOnly: Boolean = false): Set<RefType> {
    val seen = mutableSetOf<KType>()
    val refs = linkedSetOf<RefType>()
    fun walk(type: KType) {
        if (!seen.add(type)) return
        when (type) {
            is RefType -> { refs += type; walk(type.value) }
            is RecordType -> type.fields.forEach { field ->
                val buffer = type.zigDeclaration?.fields?.find { it.name == field.name }?.buffer
                if (buffer != null && field.type is SequenceType) {
                    refs += RefType(field.type, if (buffer.readOnly) RefKind.READ_ONLY else RefKind.REF)
                    walk((field.type as SequenceType).element)
                } else walk(field.type)
            }
            is SequenceType -> walk(type.element)
            else -> Unit
        }
    }
    if (root is SequenceType) refs += RefType(root, if (arrayIsReadOnly) RefKind.READ_ONLY else RefKind.REF)
    walk(root)
    return refs
}

internal fun ZigImport.withTransfers(
    slots: List<Slot>, output: KType, source: SourceInput, fn: IrElement,
): ZigImport {
    if (projected) return this
    fun content(type: KType) = when (type) {
        is RefType -> type.value
        is SequenceType -> type.element
        else -> type
    }
    val inputs = slots.mapIndexed { i, slot -> references(slot.type, !parameters[i].writable) }
    val resultRefs = references(if (output is SequenceType) output.element else output)
    val buffers = (slots.map { it.type } + output).any { it is SequenceType && it.element is RecordType }
    val nested = (slots.map { it.type } + output).any { references(content(it)).isNotEmpty() }
    if (!buffers && !nested) {
        if (pointerResult && aliases.isEmpty()) source.fail(fn, "Zig pointer result has no compatible input")
        return this
    }
    val reads = parameters.indices.filterTo(linkedSetOf()) { parameters[it].carriesStorage || inputs[it].isNotEmpty() }
    val writes = reads.filterTo(linkedSetOf()) { i -> parameters[i].writable || inputs[i].any { !it.readOnly } }
    fun matching(refs: Set<RefType>) = inputs.indices.filterTo(linkedSetOf()) { i ->
        inputs[i].any { from -> refs.any { to -> from.value == to.value && (to.readOnly || !from.readOnly) } }
    }
    val retained = matching(resultRefs)
    if (pointerResult && retained.isEmpty()) source.fail(fn, "Zig pointer result has no compatible input")
    // A mutable owner may receive a reference from any matching borrowed
    // argument. Track those edges even when Zig eventually returns an error.
    val stores = mutableSetOf<Pair<Int, Int>>()
    for (i in writes) {
        val destinations = mutableSetOf<RefType>()
        if (parameters[i].writable) destinations += references(content(slots[i].type))
        for (ref in inputs[i]) if (!ref.readOnly) destinations += references(content(ref.value))
        for (from in matching(destinations)) if (from != i) stores += from to i
    }
    return copy(transfers = ZigTransfers(reads, writes, retained, stores))
}

/** Only compile-time values can be substituted without changing evaluation
 * order. K2 folds Kotlin const val references before the IR handoff. */
internal fun Body.checkZigConstants(target: ZigImport, values: List<Expression>, node: IrCall) {
    fun constant(e: Expression): Boolean = when (e) {
        is IntegerLiteral, is BooleanLiteral, is Literal -> true
        is Construct -> e.type.zigDeclaration != null && e.values.all(::constant)
        else -> false
    }
    for ((i, param) in target.parameters.withIndex()) {
        if (!param.comptime) continue
        val site = node.arguments[i] ?: node
        val value = values[i]
        if (!constant(value))
            source.fail(site, "Zig comptime parameter '${node.symbol.owner.parameters[i].name}' requires a compile-time constant")
        if (param.text && param.element == "u8" && !(value as Literal).value.toString().let { text ->
                text.toByteArray().decodeToString() == text
            }) source.fail(site, "Zig comptime UTF-8 text contains an unpaired surrogate")
        if ((target.parameters + target.result).any { it.lengthParameter == i }) {
            val length = when (value) {
                is IntegerLiteral -> value.value.toLong()
                is Literal -> when (val n = value.value) {
                    is ULong -> n.toLong()
                    is Number -> n.toLong()
                    else -> -1L
                }
                else -> -1L
            }
            if (length !in 0..Int.MAX_VALUE.toLong())
                source.fail(site, "Zig array length must be in 0..Int.MAX_VALUE")
        }
    }
}
