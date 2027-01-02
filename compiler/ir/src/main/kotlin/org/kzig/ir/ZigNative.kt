package org.kzig.ir

import org.kzig.core.SourceSpan
import org.kzig.core.ZigDeclaration

/** Native values keep their original Zig type. No kzt_Ref tag is present in
 * a pointer, and neither the array length nor type markers occupy storage. */
enum class NativeKind { LENGTH, OPAQUE, ARRAY, POINTER, SLICE, INT, UINT, FLOAT, RESULT, ERROR, NAMED, FUNCTION, CLOSURE, TYPE }
enum class PointerSize { SINGLE, MANY, C, SLICE }

data class PointerAttributes(
    val size: PointerSize, val readOnly: Boolean = false, val alignment: Int? = null,
    val sentinel: Int? = null, val volatile: Boolean = false, val allowZero: Boolean = false,
    val addressSpace: String? = null,
)

data class ZigNative(
    val kind: NativeKind, val arguments: List<KType> = emptyList(), val number: Int = 0,
    val pointer: PointerAttributes? = null, val declaration: ZigDeclaration? = null,
    val nullable: Boolean = false, val cFunction: Boolean = false,
) : KType {
    val element get() = arguments.first()
    val isCPointer: Boolean get() {
        val attrs = pointer ?: return false
        if (kind != NativeKind.POINTER || attrs.alignment != null || attrs.addressSpace != null ||
            attrs.allowZero || attrs.sentinel != null) return false
        return when (val child = element) {
            is Scalar -> child.bytes > 0
            is RecordType -> child.explicitC && !child.identity
            is ZigNative -> child.kind == NativeKind.OPAQUE || child.isCPointer
            else -> false
        }
    }
    val hasAddress: Boolean get() = when (kind) {
        NativeKind.POINTER, NativeKind.SLICE, NativeKind.FUNCTION, NativeKind.CLOSURE -> true
        NativeKind.NAMED -> declaration?.nativeKind !in setOf(org.kzig.core.ZigNominal.ERROR, org.kzig.core.ZigNominal.ENUM)
        else -> arguments.any { it is ZigNative && it.hasAddress }
    }
    override val name: String get() = buildString {
        append("Zig").append(kind.name)
        if (number != 0) append(number)
        declaration?.let { append('_').append(it.file).append('_').append(it.name) }
        pointer?.let { append('_').append(it) }
        if (arguments.isNotEmpty()) append(arguments.joinToString(",", "<", ">") { it.name })
        if (nullable) append('?')
        if (cFunction) append("_C")
    }
}

/** Managed values travel through typed roots, never through a raw Zig pointer. */
fun KType.zigHandle(): Boolean = when (this) {
    TextType, is SequenceType -> true
    is RecordType -> opaqueZigExport || tracked()
    is OptionalType -> payload.zigHandle()
    else -> false
}

fun KType.zigClosure() = this is ZigNative && kind == NativeKind.CLOSURE

fun PhysicalFunction.hasZigHandles() = result.zigHandle() || result.zigClosure() ||
    parameters.any { it.type.zigHandle() || it.type.zigClosure() }

enum class ZigOp {
    ARRAY, GET, SET, SIZE, LEN, VALUE, WRITE, CONST, NULL, PRESENT, UNWRAP, UNREACHABLE, SLICE_PTR,
    NUMERIC, CONVERT, PLUS, MINUS, TIMES, TYPE, SIZE_OF, ALIGN_OF,
    IS_OK, IS_ERROR, DEFAULT, RECOVER, ERROR_OR_NULL, OR_THROW, SUCCESS, FAILURE, ERROR_NAME,
    FIELD, SET_FIELD, STRUCT, ENUM, UNION, UNION_IS, UNION_READ, UNION_UNSAFE,
    CALLBACK, INVOKE, CLOSURE, RETAIN, RELEASE, BORROW, BORROW_SLICE,
}

data class Projected(
    val op: ZigOp, val args: List<Expression>, override val type: KType,
    val location: SourceSpan, val member: String = "", val subject: KType? = null,
) : Expression
