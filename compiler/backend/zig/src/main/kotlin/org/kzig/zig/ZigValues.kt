package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

/** Never reinterpret a Kotlin layout as a foreign struct. In particular an
 * ordinary Zig struct and a packed one may arrange the same fields differently. */
internal fun nativeType(type: KType): Z {
    if (type is ZigNative) return ty(type)
    if (type is Scalar) return ty(type)
    if (type == TextType) return ZPtr(id("u16"), "[]", readOnly = true)
    if (type is SequenceType) return ZPtr(nativeType(type.element), "[]")
    val record = type as RecordType
    val decl = requireNotNull(record.zigDeclaration)
    val target = invoke("@import", string(decl.file)).dot(name(decl.name))
    return if (decl.typeCount == 0) target else Invoke(target, record.arguments.map(::nativeType))
}

/** Inputs are already evaluated into temporaries. A field may be projected
 * out of a flattened Kotlin record, while Zig always sees its nominal type. */
internal fun toZig(type: KType, value: Z): Z {
    if (type !is RecordType) return value
    val target = nativeType(type)
    if (type.zigDeclaration?.openTag != null)
        return cast(target, invoke("@fromBackingInt", fieldAccess(type, value, type.fields.single())))
    if (type.enumeration) {
        val cases = type.enumNames.mapIndexed { i, item -> arm(num(i), target.dot(name(item))) }
        return Switch(value.group().dot("ordinal"), cases + arm(null, id("unreachable"))).group()
    }
    return record(target, type.fields.map { f ->
        name(f.name) to toZig(f.type, fieldAccess(type, value, f))
    })
}

internal fun fromZig(type: KType, value: Z): Z {
    if (type !is RecordType) return value
    val fields = if (type.zigDeclaration?.openTag != null) {
        listOf(invoke("@backingInt", value))
    } else if (type.enumeration) {
        val cases = type.enumNames.mapIndexed { i, item -> arm(tag(name(item)), cast("i32", num(i))) }
        listOf(Switch(value, cases).group())
    } else type.fields.map { f -> fromZig(f.type, value.group().dot(name(f.name))) }
    return record(ty(type), physicalFields(type, fields))
}
