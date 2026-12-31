package org.kzig.ir

/** Logical paths are independent of layout. A projection ends partway
 * through a flattened path and therefore has no contiguous address. */
class PhysicalPath(
    val fields: List<Field>,
    val host: RecordType,
    val prefix: List<Field>,
) {
    val projected get() = prefix.isNotEmpty()
}

fun RecordType.locate(path: List<Field>): PhysicalPath {
    var host = this
    val fields = mutableListOf<Field>()
    val pending = mutableListOf<Field>()
    for ((i, field) in path.withIndex()) {
        pending.add(field)
        val member = host.layout.paths[pending] ?: continue
        fields.add(member)
        pending.clear()
        if (i < path.lastIndex) host = member.type as RecordType
    }
    return PhysicalPath(fields, host, pending)
}

/** K2 receiver temporaries for compound assignments alias the original
 * projected location. Keep the enclosing address and the logical path. */
class FieldLocation(val root: Expression, val path: List<Field>, val alias: Slot? = null) {
    val owner get() = root.type as RecordType
    val physical get() = owner.locate(path)
}

data class ProjectedMethod(val symbol: String, val owner: RecordType, val path: List<Field>) {
    fun bind(receiver: Slot) = FieldLocation(Read(Slot(receiver.name, owner)), path, receiver)
}

fun Expression.fieldLocation(self: FieldLocation? = null): FieldLocation? = when (this) {
    is GetField -> {
        val parent = if (!receiver.type.byReference) receiver.fieldLocation(self) else null
        if (parent == null) FieldLocation(receiver, listOf(field))
        else FieldLocation(parent.root, parent.path + field, parent.alias)
    }
    is Read -> if (slot == self?.alias) self else slot.alias?.fieldLocation(self)?.takeIf { it.physical.projected }?.let {
        FieldLocation(it.root, it.path, slot)
    }
    else -> null
}

fun Expression.projected(): Boolean = fieldLocation()?.physical?.projected == true
