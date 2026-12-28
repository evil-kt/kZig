package org.kzig.zig

import org.kzig.ir.*

/** Use ordered extern structs even for adaptive records. kZig already chose field order. */
internal fun recordDefinition(record: RecordType): List<String> = buildList {
    val id = name(record.name)
    val layout = record.layout
    add("const $id = extern struct {")
    if (layout.physical.isEmpty()) add("    kzt_empty: u8 = 0,")
    for (field in layout.physical) add("    ${name(field.name)}: ${type(field.type)},")
    add("};")
    add("comptime {")
    add("    if (@sizeOf($id) != ${layout.size} or @alignOf($id) != ${layout.alignment}) @compileError(\"kZig layout mismatch\");")
    for ((field, offset) in layout.offsets) {
        val escaped = field.name.replace("\\", "\\\\").replace("\"", "\\\"")
        add("    if (@offsetOf($id, \"$escaped\") != $offset) @compileError(\"kZig field layout mismatch\");")
    }
    add("}")
    val scan = layout.scan.joinToString()
    add("const ${name("kzt_scan_${record.name}")} = [_]usize{ $scan };")
    if (!record.identity || record.data) {
        val repr = type(record)
        val equal = record.dataFields.map { field ->
            equality(field.type, fieldAccess(record, "a", field), fieldAccess(record, "b", field), false)
        }
        val params = if (equal.isEmpty()) "_: $repr, _: $repr" else "a: $repr, b: $repr"
        add("fn ${name("kzt_eq_${record.name}")}($params) bool {")
        if (record.identity && equal.isNotEmpty()) {
            add("    if (a.bits == b.bits) return true;")
            add("    if (a.bits == 0 or b.bits == 0) return false;")
        }
        add("    return ${equal.joinToString(" and ").ifEmpty { "true" }};")
        add("}")
        val param = if (record.dataFields.isEmpty()) "_" else "object"
        add("fn ${name("kzt_hash_${record.name}")}($param: $repr) i32 {")
        if (record.identity && record.dataFields.isNotEmpty()) add("    if (object.bits == 0) return 0;")
        add(if (record.dataFields.isEmpty()) "    const result: i32 = 0;" else "    var result: i32 = 0;")
        for (field in record.dataFields) {
            val part = hashCodeOf(field.type, fieldAccess(record, "object", field))
            add("    result = result *% 31 +% ($part);")
        }
        add("    return result;")
        add("}")
    }
}

internal fun equality(type: KType, a: String, b: String, identity: Boolean, ieee: Boolean = false): String =
    if (type is OptionalType) {
        val inner = equality(type.payload, "($a).payload", "($b).payload", identity, ieee)
        "(if (($a).has and ($b).has) $inner else ($a).has == ($b).has)"
    } else if (type is RecordType && type.enumeration) {
        "(($a).ordinal == ($b).ordinal)"
    } else if (type is RecordType && type.identity && (identity || !type.data)) {
        "(($a).bits == ($b).bits)"
    } else if (type.floating && !ieee) {
        "(${canonicalBits(type, a)} == ${canonicalBits(type, b)})"
    } else if (type is SequenceType) {
        "(($a).bits == ($b).bits)"
    } else if (type == TextType) {
        "($a).equals($b)"
    } else if (type is ExceptionType) {
        "(($a).id == ($b).id)"
    } else if (type is RefType) {
        "(($a).addressOf() == ($b).addressOf())"
    } else if (type is DynamicType) {
        if (identity) "kzt_identical($a, $b)" else "kzt_equal($a, $b)"
    } else if (type is RecordType && !identity && (type.data || !type.identity)) {
        "${name("kzt_eq_${type.name}")}($a, $b)"
    } else "($a == $b)"

internal fun fieldAccess(owner: KType, value: String, field: Field): String {
    val base = if (owner is RecordType && owner.identity) "($value).ptr(${name(owner.name)})" else "($value)"
    return "$base.${name(field.name)}"
}

internal fun runtime(path: String): String =
    requireNotNull(ZigEmitter::class.java.getResource("/runtime/$path.zig")).readText().trimEnd()

private fun canonicalBits(type: KType, value: String): String {
    val repr = if (type == Scalar.FLOAT) "u32" else "u64"
    val nan = if (type == Scalar.FLOAT) "0x7fc00000" else "0x7ff8000000000000"
    return "(if ($value != $value) @as($repr, $nan) else @as($repr, @bitCast($value)))"
}

private fun fold64(bits: String): String =
    "@as(i32, @bitCast(@as(u32, @truncate($bits ^ ($bits >> 32)))))"

internal fun hashCodeOf(type: KType, value: String): String = when (type) {
    Scalar.BOOL -> "(if ($value) @as(i32, 1231) else @as(i32, 1237))"
    Scalar.UBYTE -> "@as(i32, @as(i8, @bitCast($value)))"
    Scalar.USHORT -> "@as(i32, @as(i16, @bitCast($value)))"
    Scalar.UINT -> "@as(i32, @bitCast($value))"
    Scalar.ULONG -> fold64(value)
    Scalar.LONG -> fold64("@as(u64, @bitCast($value))")
    Scalar.FLOAT -> "@as(i32, @bitCast(${canonicalBits(type, value)}))"
    Scalar.DOUBLE -> fold64(canonicalBits(type, value))
    Scalar.UNIT, Scalar.NEVER -> "@as(i32, 0)"
    is Scalar -> "@as(i32, $value)"
    TextType -> "($value).hashCode()"
    is DynamicType -> "kzt_dynamic_hash($value)"
    is RecordType -> if (!type.identity || type.data) "${name("kzt_hash_${type.name}")}($value)" else fold64("($value).bits")
    is SequenceType -> fold64("($value).bits")
    is RefType -> fold64("($value).addressOf()")
    is ExceptionType -> fold64("($value).id")
    is OptionalType -> "(if (($value).has) ${hashCodeOf(type.payload, "($value).payload")} else @as(i32, 0))"
}
