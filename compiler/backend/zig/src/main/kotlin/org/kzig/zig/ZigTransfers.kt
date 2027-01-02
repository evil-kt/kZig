package org.kzig.zig

import org.kzig.core.ZigShape
import org.kzig.core.ZigType
import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

/** Native storage is call-local. Only the per-program type identifier and
 * exact original handle can authorize an address to cross back into Kotlin. */
internal class Transfers(val program: Program, val ctx: Z) {
    private fun tagOf(type: KType): Z = num(when (type) {
        is Scalar -> type.ordinal
        is RecordType -> Scalar.entries.size + program.records.indexOf(type).also { check(it >= 0) }
        else -> error("unsupported native pointee $type")
    })

    fun encoder(type: KType) = if (type is RecordType) id(name("kzt_into_${type.name}")) else id("null")
    fun decoder(type: KType) = if (type is RecordType) id(name("kzt_from_${type.name}")) else id("null")

    fun borrow(ref: RefType, value: Z): Z {
        val type = ref.value
        return ctx.call("borrow", ty(type), nativeType(type), tagOf(type), value,
            bool(!ref.readOnly), bool(ref.nullable), encoder(type), decoder(type))
    }

    fun recover(ref: RefType, pointer: Z) =
        ctx.call("recover", tagOf(ref.value), pointer, bool(!ref.readOnly), bool(ref.nullable))

    fun buffer(type: KType, native: Z, value: Z, writable: Boolean) =
        ctx.call("buffer", ty(type), native, tagOf(type), value, bool(writable), encoder(type), decoder(type))

    fun encode(type: KType, value: Z, field: ZigType?): Z = when (type) {
        is SequenceType -> {
            val view = requireNotNull(field)
            val native = if (type.element is Scalar && view.generic == null) id(view.element) else nativeType(type.element)
            val data = buffer(type.element, native, value, view.writable).tried().group()
            when (view.shape) {
                ZigShape.SLICE -> data
                ZigShape.MANY_POINTER -> data.dot("ptr")
                ZigShape.ARRAY_POINTER -> id("kzt_ZigValues").call("fixed", native, num(requireNotNull(view.length)), data).tried()
                else -> error("unsupported Zig array field")
            }
        }
        is RefType -> borrow(type, value).tried()
        is RecordType -> Invoke(encoder(type), listOf(ctx, value)).tried()
        else -> value
    }

    fun decode(type: KType, value: Z, field: ZigType?): Z = when (type) {
        is SequenceType -> {
            val view = requireNotNull(field)
            val slice = view.shape == ZigShape.SLICE
            val pointer = if (slice) value.dot("ptr") else value
            val size = if (slice) value.dot("len") else view.length?.let(::num) ?: id("null")
            ctx.call("recoverBuffer", tagOf(type.element), pointer, size, bool(view.writable)).tried()
        }
        is RefType -> recover(type, value).tried()
        is RecordType -> Invoke(decoder(type), listOf(ctx, value)).tried()
        else -> value
    }
}

/** Emit one pair per concrete Kotlin/Zig record. Pointer targets are
 * scheduled by the runtime, never expanded recursively by the emitter. */
internal fun Program.zigValueAdapters(): List<Z> = buildList {
    val records = linkedSetOf<RecordType>()
    fun visit(type: KType) {
        when (type) {
            is RefType -> visit(type.value)
            is SequenceType -> visit(type.element)
            is RecordType -> if (records.add(type)) type.fields.forEach { visit(it.type) }
            else -> Unit
        }
    }
    for (fn in functions) if (fn.zigImport?.transfers != null) {
        fn.parameters.forEach { visit(it.type) }
        visit(fn.result)
    }
    val transfers = Transfers(this@zigValueAdapters, id("ctx"))
    for (type in records) {
        val value = id("value")
        val native = nativeType(type)
        val kotlin = ty(type)
        val context = (if (type.tracked()) "ctx" else "_") to ZPtr(id("kzt_ZigValues"))
        fun buffer(field: Field) = type.zigDeclaration?.fields?.find { it.name == field.name }?.buffer
        val into = if (!type.tracked()) toZig(type, value) else record(native, type.fields.map { field ->
            name(field.name) to transfers.encode(field.type, fieldAccess(type, value, field), buffer(field))
        })
        val out = if (!type.tracked()) fromZig(type, value) else record(kotlin, physicalFields(type,
            type.fields.map { field -> transfers.decode(field.type, value.dot(name(field.name)), buffer(field)) }))
        add(ZFn("", transfers.encoder(type).text, listOf(context, "value" to kotlin),
            id("anyerror").op("!", native), block(ret(into))))
        add(ZFn("", transfers.decoder(type).text, listOf(context, "value" to native),
            id("anyerror").op("!", kotlin), block(ret(out))))
    }
}
