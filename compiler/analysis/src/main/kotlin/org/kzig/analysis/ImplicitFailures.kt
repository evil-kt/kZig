package org.kzig.analysis

import org.kzig.core.SourceSpan
import org.kzig.ir.*
import org.kzig.ir.ThrowableTypes as Errors

private fun Expression.integerConstant(): Long? = when (this) {
    is IntegerLiteral -> value.toLong()
    is Literal -> (value as? Number)?.toLong()
    else -> null
}

/**
 * Kotlin failures corresponding to generated checks. Ordinary allocation
 * failure is recorded alongside the allocation itself. Neither a fallible
 * calling convention nor a trap is evidence of an escaping Kotlin exception.
 */
internal fun Expression.implicitFailures(at: SourceSpan, emit: (ExceptionType, String, SourceSpan) -> Unit) {
    when (this) {
        is Binary -> if ((op == Operator.DIVIDE || op == Operator.REMAINDER) &&
            left.type != Scalar.FLOAT && left.type != Scalar.DOUBLE && (right.integerConstant() ?: 0L) == 0L) {
            emit(Errors.arithmetic, "integer ${op.name.lowercase()}", at)
        }
        is RequirePresent -> if (checked || value.type !is OptionalType) {
            emit(Errors.nullPointer, "non-null assertion", at)
        }
        is Unpack -> if (!provenReference) {
            if (mode != CastMode.SAFE) emit(Errors.cast, "cast to ${target.name}", at)
            if (mode == CastMode.REQUIRED && sourceNullable) emit(Errors.nullPointer, "null cast", at)
        }
        is NewSequence -> if ((size.integerConstant() ?: -1L) < 0L) {
            val invalid = if (type.kind == SequenceKind.ARRAY) Errors.negativeSize else Errors.argument
            emit(invalid, "invalid collection length", location)
        }
        is SequenceCall -> when (op) {
            SequenceOp.GET -> emit(boundsFailure, "collection index", location)
            SequenceOp.SET, SequenceOp.REPLACE -> emit(Errors.arrayBounds, "collection index", location)
            SequenceOp.ADD -> emit(Errors.memory, "possible list growth", location)
            SequenceOp.COPY, SequenceOp.REVERSE, SequenceOp.SIZE, SequenceOp.STRIDE -> Unit
        }
        is Projected -> when (op) {
            ZigOp.CLOSURE, ZigOp.RETAIN, ZigOp.RELEASE -> emit(Errors.state, "ZigClosure lifetime", location)
            ZigOp.INVOKE -> if (args.first().type.zigClosure()) emit(Errors.state, "ZigClosure call", location)
            ZigOp.OR_THROW, ZigOp.UNION_READ -> emit(Errors.state, "Zig projection", location)
            ZigOp.UNWRAP -> if (member == "checked") emit(Errors.nullPointer, "null Zig pointer", location)
            ZigOp.GET, ZigOp.SET -> {
                val native = args.first().type as ZigNative
                if (native.kind == NativeKind.SLICE || native.kind == NativeKind.ARRAY && args[1] !is IntegerLiteral)
                    emit(Errors.arrayBounds, "native index", location)
            }
            else -> Unit
        }
        is Call -> zig?.let { native ->
            if (native.checksLength || native.checksEncoding || native.pointerResult || native.transfers != null)
                emit(Errors.argument, "Zig argument or result", location)
            if (native.fallible) {
                emit(Errors.bounds, "Zig bounds", location)
                if (!native.bundled) {
                    emit(Errors.memory, "Zig allocation", location)
                    emit(Errors.state, "Zig error", location)
                }
            }
        }
        is TextCall -> when (op) {
            TextOp.GET -> emit(Errors.arrayBounds, "string index", location)
            TextOp.PART -> emit(Errors.bounds, "substring", location)
            TextOp.FROM_CHARS -> Unit
            TextOp.READ_UTF8, TextOp.WRITE_UTF8 -> emit(Errors.argument, "UTF-8 conversion", location)
            TextOp.DYNAMIC -> emit(Errors.state, "dynamic rendering", location)
            TextOp.PARSE -> {
                if (type !is OptionalType) emit(Errors.numberFormat, "integer parsing", location)
                if (args.size > 1 && (args[1].integerConstant() ?: 0) !in 2L..36L) {
                    emit(Errors.argument, "invalid radix", location)
                }
            }
            TextOp.LENGTH, TextOp.EMPTY, TextOp.BLANK, TextOp.COMPARE, TextOp.TRIM,
            TextOp.CONCAT, TextOp.CHARS, TextOp.SCALAR -> Unit
        }
        is Print -> emit(Errors.state, "standard output", location)
        is ReadLine -> {
            emit(Errors.state, "standard input", location)
            if (!nullable) emit(Errors.eof, "end of input", location)
        }
        is Shared -> when (op) {
            SharedOp.ROOT, SharedOp.OPEN, SharedOp.WEAK, SharedOp.OPEN_WEAK ->
                emit(Errors.state, "global $op", location)
            SharedOp.COLLECT -> emit(Errors.memory, "GlobalGC.collect", location)
            SharedOp.TOKEN, SharedOp.RELEASE, SharedOp.RELEASE_WEAK, SharedOp.LIVE -> Unit
        }
        is ParallelInt -> {
            emit(Errors.state, "worker start", location)
            if ((count.integerConstant() ?: -1L) !in 0L..64L) emit(Errors.argument, "worker count", location)
        }
        is StepTask -> emit(Errors.state, "task $op", location)
        else -> Unit
    }
}
