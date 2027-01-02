package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

internal fun memberPath(base: Z, fields: List<Field>) =
    fields.fold(base) { owner, field -> owner.dot(name(field.name)) }

internal fun fieldAccess(owner: RecordType, value: Z, field: Field): Z {
    val base = if (owner.identity) invoke("kzt_data", id(name(owner.name)), value) else value.group()
    return readPath(owner, base, listOf(field))
}

internal fun readPath(owner: RecordType, base: Z, path: List<Field>): Z {
    val location = owner.locate(path)
    if (!location.projected) return memberPath(base, location.fields)
    val result = path.last().type as RecordType
    return record(id(name(result.name)), result.layout.physical.map { leaf ->
        name(leaf.name) to readPath(owner, base, path + leaf.path)
    })
}

internal fun physicalFields(record: RecordType, args: List<Z>): List<Pair<String, Z>> {
    if (!record.layout.flattened) return record.fields.zip(args) { field, value -> name(field.name) to value }
    return record.layout.physical.map { leaf ->
        val head = leaf.path.first()
        val value = args[record.fields.indexOf(head)]
        name(leaf.name) to if (leaf.path.size == 1) value
            else readPath(head.type as RecordType, value.group().group(), leaf.path.drop(1))
    }
}

private fun canonicalBits(type: KType, value: Z): Z {
    val repr = if (type == Scalar.FLOAT) "u32" else "u64"
    val nan = if (type == Scalar.FLOAT) "0x7fc00000" else "0x7ff8000000000000"
    return ZIf(value.ne(value), cast(repr, number(nan)), cast(repr, invoke("@bitCast", value))).group()
}

internal fun equality(type: KType, a: Z, b: Z, identity: Boolean, ieee: Boolean = false): Z {
    fun compare(field: String) = a.group().dot(field).eq(b.group().dot(field)).group()
    return when {
        type is OptionalType -> {
            val inner = equality(type.payload, a.group().dot("payload"), b.group().dot("payload"), identity, ieee)
            val left = a.group().dot("has")
            val right = b.group().dot("has")
            ZIf(left.op("and", right), inner, left.eq(right)).group()
        }
        type is ZigNative && type.kind == NativeKind.ARRAY ->
            invoke("@import", string("std")).dot("mem").call("eql", id("u8"), nativeBytes(a), nativeBytes(b))
        type is RecordType && type.enumeration -> compare("ordinal")
        type is RecordType && type.identity && (identity || !type.data) -> compare("bits")
        type.floating && !ieee -> canonicalBits(type, a).eq(canonicalBits(type, b)).group()
        type is SequenceType -> compare("bits")
        type == TextType -> a.group().call("equals", b)
        type is ExceptionType -> compare("id")
        type is RefType -> a.group().call("addressOf").eq(b.group().call("addressOf")).group()
        type is DynamicType -> invoke(if (identity) "kzt_identical" else "kzt_equal", a, b)
        type is RecordType -> invoke(name("kzt_eq_${type.name}"), a, b)
        else -> a.eq(b).group()
    }
}

private fun fold64(bits: Z): Z = cast("i32", invoke("@bitCast", cast("u32",
    invoke("@truncate", bits.op("^", bits.op(">>", num(32)).group())))))

private fun nativeBytes(value: Z) =
    invoke("@import", string("std")).dot("mem").call("asBytes", value.group().addr())

internal fun hashCodeOf(type: KType, value: Z): Z = when (type) {
    is ZigNative -> when (type.kind) {
        NativeKind.POINTER, NativeKind.FUNCTION -> fold64(invoke("@intFromPtr", value))
        else -> fold64(invoke("@import", string("std")).dot("hash").dot("Wyhash").call("hash", num(0), nativeBytes(value)))
    }
    Scalar.BOOL -> ZIf(value, cast("i32", num(1231)), cast("i32", num(1237))).group()
    Scalar.UBYTE -> cast("i32", cast("i8", invoke("@bitCast", value)))
    Scalar.USHORT -> cast("i32", cast("i16", invoke("@bitCast", value)))
    Scalar.UINT -> cast("i32", invoke("@bitCast", value))
    Scalar.ULONG -> fold64(value)
    Scalar.LONG -> fold64(cast("u64", invoke("@bitCast", value)))
    Scalar.FLOAT -> cast("i32", invoke("@bitCast", canonicalBits(type, value)))
    Scalar.DOUBLE -> fold64(canonicalBits(type, value))
    Scalar.UNIT, Scalar.NEVER -> cast("i32", num(0))
    is Scalar -> cast("i32", value)
    TextType -> value.group().call("hashCode")
    is DynamicType -> invoke("kzt_dynamic_hash", value)
    is RecordType -> if (!type.identity || type.data) invoke(name("kzt_hash_${type.name}"), value) else fold64(value.group().dot("bits"))
    is SequenceType -> fold64(value.group().dot("bits"))
    is RefType -> fold64(value.group().call("addressOf"))
    is ExceptionType -> fold64(value.group().dot("id"))
    is OptionalType -> ZIf(value.group().dot("has"), hashCodeOf(type.payload, value.group().dot("payload")), cast("i32", num(0))).group()
}

internal fun checkLayout(test: Z, message: String) = ZIf(test, invoke("@compileError", string(message)))

/** Every emitted aggregate preserves the physical order fixed by the layout planner. */
internal fun Program.recordDefinition(record: RecordType): List<Z> = buildList {
    val symbol = name(record.name)
    val t = id(symbol)
    val layout = record.layout
    val members = buildList<Z> {
        if (layout.physical.isEmpty()) add(FieldDecl("kzt_empty", id("u8"), num(0)))
        for (field in layout.physical) add(FieldDecl(name(field.name), ty(field.type)))
        if (!record.zigHandle()) kotlinClasses[record]?.let { addAll(kotlinFunctions(it.members, grouped = true)) }
        if (record.identity) add(Binding(false, name("kzig.type"), null,
            id("kzt_type_table").at(num(tag(record))), public = true))
    }
    add(letZ(symbol, Container(members, external = true)))
    val checks = buildList {
        fun offset(base: Z, field: String) = invoke("@offsetOf", base, string(field))
        fun size(base: Z) = invoke("@sizeOf", base)
        fun align(base: Z) = invoke("@alignOf", base)
        add(checkLayout(size(t).ne(num(layout.size)).op("or", align(t).ne(num(layout.alignment))), "kZig layout mismatch"))
        if (record.identity) {
            val shape = objectLayout(record)
            val cell = invoke("kzt_Payload", t)
            if (shape.headerSize != 0) add(checkLayout(offset(cell, "head").ne(num(0))
                .op("or", size(id("kzt_Header")).ne(num(shape.headerSize))), "kZig header mismatch"))
            add(checkLayout(offset(cell, "data").ne(num(shape.payloadOffset))
                .op("or", size(cell).ne(num(shape.size))).op("or", align(cell).ne(num(shape.alignment))), "kZig object layout mismatch"))
            shape.monitorOffset?.let { add(checkLayout(offset(cell, "monitor").ne(num(it)), "kZig monitor layout mismatch")) }
        }
        for ((field, position) in layout.offsets)
            add(checkLayout(offset(t, field.name).ne(num(position)), "kZig field layout mismatch"))
    }
    add(Prefix("comptime", ZBlock(checks)))
    add(letZ(name("kzt_scan_${record.name}"), arrayOfZ(id("usize"), layout.scan.map(::num))))
    if (!record.identity || record.data) {
        val repr = ty(record)
        val equal = record.dataFields.map { f ->
            equality(f.type, fieldAccess(record, id("a"), f), fieldAccess(record, id("b"), f), false)
        }
        fun param(n: String) = (if (equal.isEmpty()) "_" else n) to repr
        add(ZFn("", name("kzt_eq_${record.name}"), listOf(param("a"), param("b")), id("bool"), ZBlock(buildList {
            if (record.identity && equal.isNotEmpty()) {
                val a = id("a").dot("bits")
                val b = id("b").dot("bits")
                add(ZIf(a.eq(b), ret(bool(true))))
                add(ZIf(a.eq(num(0)).op("or", b.eq(num(0))), ret(bool(false))))
            }
            add(ret(equal.joined("and", true)))
        })))
        val input = id("object")
        val result = id("result")
        add(ZFn("", name("kzt_hash_${record.name}"), listOf(param("object")), id("i32"), ZBlock(buildList {
            if (record.identity && equal.isNotEmpty()) add(ZIf(input.dot("bits").eq(num(0)), ret(num(0))))
            add(Binding(equal.isNotEmpty(), "result", id("i32"), num(0)))
            for (f in record.dataFields) {
                val part = hashCodeOf(f.type, fieldAccess(record, input, f))
                add(result.assign(result.op("*%", num(31)).op("+%", part.group())))
            }
            add(ret(result))
        })))
    }
}
