package org.kzig.ir

/** Permission follows a view, including references reached through inline values. */
fun Expression.restricted(): Boolean = when (this) {
    is MakeOptional -> value?.restricted() == true
    is RequirePresent -> value.restricted()
    is ReadOnly, is IntTable -> true
    is Read -> slot.readOnly || slot.alias?.restricted() == true
    is Deref -> reference.restricted()
    is GetField -> receiver.restricted() || (type as? RefType)?.readOnly == true
    is SequenceCall -> op == SequenceOp.GET && args.first().restricted()
    is Choice -> arms.any { it.second.restricted() }
    is Block -> value.restricted()
    else -> (type as? RefType)?.readOnly == true
}

fun Expression.stable(): Boolean = when (this) {
    is Read, is Deref -> true
    is GetField -> receiver.type.byReference || receiver.stable()
    is SequenceCall -> op == SequenceOp.GET && (args.first().type as SequenceType).kind == SequenceKind.ARRAY
    else -> false
}

fun Expression.writable(): Boolean = !restricted() && when (this) {
    is Read -> slot.alias?.writable() ?: slot.mutable
    is GetField -> field.mutable && (receiver.type.byReference || receiver.writable())
    is SequenceCall -> stable()
    is Deref -> true
    else -> false
}

fun Expression.rootSlot(): Slot? = when (this) {
    is Read -> slot.alias?.rootSlot() ?: slot
    is GetField -> if (receiver.type.byReference) null else receiver.rootSlot()
    else -> null
}

/** A widened root descriptor retains its generation check. A known direct
 * address cannot become an invalidated root handle. */
fun Expression.requiresRootCheck(): Boolean = (type as? RefType)?.mayHoldRoot == true && !isDirectBorrow()

fun Expression.isDirectBorrow(): Boolean = when (this) {
    is Address -> direct && storage.rootSlot()?.promoted != true
    is ReadOnly -> reference.isDirectBorrow()
    is Read -> slot.refSource?.isDirectBorrow() == true
    else -> false
}

fun KType.alwaysAligned(): Boolean {
    // Layout validation runs after lowering. Do not recurse indefinitely on
    // a malformed inline cycle while deciding a borrow's fast path.
    val active = mutableSetOf<RecordType>()
    fun aligned(type: KType): Boolean = when (type) {
        is Scalar -> type.bytes >= 4
        is ZigNative -> type.kind == NativeKind.POINTER || type.kind == NativeKind.SLICE ||
            type.kind == NativeKind.ARRAY && aligned(type.element)
        is OptionalType -> aligned(type.payload)
        is RecordType -> when {
            type.identity -> true
            !active.add(type) -> false
            else -> type.fields.any { aligned(it.type) }.also { active.remove(type) }
        }
        else -> true
    }
    return aligned(this)
}
