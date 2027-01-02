@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.kzig.core.*
import org.kzig.ir.*

internal fun checkNativeStorage(type: KType, source: SourceInput, at: IrElement) {
    if (type is ZigNative && type.kind in setOf(NativeKind.LENGTH, NativeKind.OPAQUE, NativeKind.TYPE))
        source.fail(at, "Zig lengths, type tokens and opaque targets have no runtime value representation")
}

/** Marker interpretation is confined to the synthetic zig.types module.
 * User-defined marker subtypes cannot change the native ABI. */
internal fun Types.projection(type: IrType, source: SourceInput, at: IrElement): ZigNative? {
    val klass = type.classOrNull?.owner ?: return null
    val fq = klass.fqNameWhenAvailable?.asString() ?: return null
    if (!fq.startsWith("zig.")) return null
    val named = nativeDeclaration(klass)
    if (named == null && !fq.startsWith("zig.types.")) return null
    fun fail(message: String): Nothing = source.fail(at, message)
    fun marker(t: IrType): String {
        val cls = t.classOrNull?.owner ?: fail("expected a concrete Zig marker")
        if (sourceOf(cls)?.module != "<builtins>") fail("unrecognized Zig marker ${cls.name}")
        return cls.name.asString()
    }
    fun IrType.params() = (this as IrSimpleType).arguments.map {
        it.typeOrNull ?: fail("Zig projections require invariant concrete arguments")
    }
    fun length(t: IrType): Int {
        val n = if (t.classOrNull == null) {
            val arg = resolve(t, source, at) as? ZigNative
            arg?.takeIf { it.kind == NativeKind.LENGTH }?.number
        } else marker(t).removePrefix("N").toIntOrNull()
        return n ?: fail("expected a compiler-generated length such as N16")
    }
    fun value(t: IrType): KType {
        val inner = resolve(t, source, at)
        if (inner !is ZigNative && inner !is Scalar && !(inner is RecordType && inner.explicitC && !inner.identity))
            fail("managed ${inner.name} cannot be embedded in a native Zig value")
        if (inner is ZigNative && inner.kind in setOf(NativeKind.LENGTH, NativeKind.TYPE))
            fail("a comptime marker cannot be stored in a Zig value")
        return inner
    }
    fun attrs(t: IrType): PointerAttributes {
        val p = t.params()
        return when (val mark = marker(t)) {
            "ZigSingleMutable", "ZigSingleConst" -> PointerAttributes(PointerSize.SINGLE, mark.endsWith("Const"))
            "ZigManyMutable", "ZigManyConst" -> PointerAttributes(PointerSize.MANY, mark.endsWith("Const"))
            "ZigCMutable", "ZigCConst" -> PointerAttributes(PointerSize.C, mark.endsWith("Const"))
            "ZigMutable", "ZigReadOnly" -> PointerAttributes(PointerSize.SLICE, mark == "ZigReadOnly")
            "ZigVolatile" -> attrs(p.single()).copy(volatile = true)
            "ZigAllowZero" -> attrs(p.single()).copy(allowZero = true)
            "ZigAddressSpace" -> {
                val space = marker(p.first())
                if (!space.startsWith("ZigSpace_")) fail("expected a Zig address space")
                attrs(p.last()).copy(addressSpace = space.removePrefix("ZigSpace_"))
            }
            "ZigAligned" -> {
                val n = length(p.first())
                if (n <= 0 || n and (n - 1) != 0) fail("Zig alignment must be a positive power of two")
                attrs(p.last()).copy(alignment = n)
            }
            "ZigSentinel" -> {
                val child = attrs(p.last())
                if (child.size !in setOf(PointerSize.MANY, PointerSize.SLICE)) fail("sentinels require a slice or many pointer")
                child.copy(sentinel = length(p.first()))
            }
            else -> fail("unknown Zig pointer specification '$mark'")
        }
    }
    val params = type.params()
    if (named != null) {
        val args = params.mapIndexed { i, arg ->
            if (i in named.lengths) ZigNative(NativeKind.LENGTH, number = length(arg)) else value(arg)
        }
        return ZigNative(NativeKind.NAMED, arguments = args, declaration = named, nullable = type.isNullable())
    }
    val native = when (val name = marker(type)) {
        "ZigPtr", "ZigSlice" -> {
            val p = attrs(params.last())
            val slice = name == "ZigSlice"
            if (slice != (p.size == PointerSize.SLICE)) fail("incompatible Zig pointer or slice specification")
            val child = value(params.first())
            if (child == Scalar.UNIT || child == Scalar.NEVER) fail("use ZigOpaque to represent an opaque pointer")
            ZigNative(if (slice) NativeKind.SLICE else NativeKind.POINTER, listOf(child), pointer = p)
        }
        "ZigArray" -> ZigNative(NativeKind.ARRAY, listOf(value(params.first())), length(params.last()))
        "ZigInt", "ZigUInt", "ZigFloat" -> {
            val bits = length(params.single())
            val kind = when (name) { "ZigInt" -> NativeKind.INT; "ZigUInt" -> NativeKind.UINT; else -> NativeKind.FLOAT }
            if (bits !in 1..65535 || kind == NativeKind.FLOAT && bits !in setOf(16, 32, 64, 80, 128))
                fail("invalid Zig bit width $bits for $name")
            ZigNative(kind, number = bits)
        }
        "ZigType" -> ZigNative(NativeKind.TYPE, listOf(value(params.single())))
        "ZigOpaque" -> ZigNative(NativeKind.OPAQUE)
        "ZigError" -> ZigNative(NativeKind.ERROR)
        "ZigUnion" -> (value(params.single()) as? ZigNative)?.takeIf {
            it.declaration?.nativeKind in setOf(ZigNominal.UNION, ZigNominal.TAGGED_UNION)
        } ?: fail("ZigUnion requires an imported union type")
        "ZigResult" -> {
            val error = value(params.last()) as? ZigNative ?: fail("expected a Zig error set")
            if (error.kind != NativeKind.ERROR && error.declaration?.nativeKind != ZigNominal.ERROR)
                fail("expected a Zig error set")
            ZigNative(NativeKind.RESULT, listOf(value(params.first()), error))
        }
        "ZigFunction", "ZigCFunction", "ZigClosure" -> {
            val signature = params.single()
            if (signature.classFqName?.asString()?.matches(Regex("kotlin\\.(?:reflect\\.K)?Function[0-9]+")) != true)
                fail("ZigFunction needs a concrete non-suspend function type")
            if (name == "ZigClosure") {
                val shape = signature.params().map { resolve(it, source, at) }
                if (shape.any { it !is Scalar || it == Scalar.NEVER } || Scalar.UNIT in shape.dropLast(1))
                    fail("ZigClosure requires a scalar signature, with Unit allowed only as a result")
                ZigNative(NativeKind.CLOSURE, shape)
            } else ZigNative(NativeKind.FUNCTION, signature.params().map(::value), cFunction = name == "ZigCFunction")
        }
        else -> if (name.matches(Regex("N[0-9]+"))) ZigNative(NativeKind.LENGTH, number = length(type))
            else fail("'$name' only describes a Zig type")
    }
    if (type.isNullable() && native.kind !in setOf(NativeKind.POINTER, NativeKind.ERROR, NativeKind.FUNCTION))
        fail("nullable Zig values currently require a pointer or error")
    return native.copy(nullable = type.isNullable())
}
