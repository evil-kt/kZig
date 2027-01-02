@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.types.classOrNull
import org.kzig.core.SourceSpan
import org.kzig.ir.*

internal fun Body.exceptionMessage(receiver: Expression, at: SourceSpan): ExceptionMessage {
    types.usesText = true
    if (types.diagnostics.isEmpty()) return ExceptionMessage(receiver)
    allocates = true
    mayFail = true
    return ExceptionMessage(receiver, at)
}

private fun Body.once(value: Expression, at: SourceSpan, use: (Read) -> Expression): Expression {
    val slot = Slot(unique("kzc_exception", names), value.type, source = at).also { it.read = true }
    return Block(listOf(Let(slot, value)), use(Read(slot)))
}

// Throwable(cause) uses cause?.toString(), including the concrete class name.
// Keep intermediate strings in normal IR locals so allocation and GC see them.
internal fun Body.exceptionText(value: Expression, at: SourceSpan): Expression {
    types.usesText = true
    allocates = true
    return once(value, at) { failure ->
        once(exceptionMessage(failure, at), at) { message ->
            Choice(listOf(
                Equal(message, MakeOptional(OptionalType(TextType)), false) to ExceptionName(failure, false),
                BooleanLiteral(true) to TextCall(TextOp.CONCAT, listOf(
                    ExceptionName(failure, true), RequirePresent(message, checked = false),
                ), TextType, at),
            ), TextType)
        }
    }
}

internal fun Body.exception(type: ExceptionType, node: IrConstructorCall): Expression {
    val at = source.at(node)
    types.exceptionMessages[type]?.let {
        types.usesText = true
        return NewException(type, Literal(it, TextType))
    }
    val args = node.arguments
    if (args.isEmpty()) return NewException(type, null)
    val raw = args.first() ?: source.fail(node, "missing exception argument")
    // A literal lambda passed to assert has a concrete result even though
    // the public callback type is () -> Any. Preserve its lexical environment
    // and avoid boxing solely to immediately render or retain that result.
    val lazy = if (type == ThrowableTypes.assertion && raw is IrCall && raw.symbol.owner.name.asString() == "invoke")
        inlineCalls.forwarded(raw.arguments.singleOrNull(), concreteTail = true) else null
    val first = lazy?.invoke(emptyList()) ?: expression(raw)
    if (first.type == Scalar.NEVER) return first
    if (type == ThrowableTypes.assertion && args.size == 1 && first.type is DynamicType) {
        // AssertionError(Any?) also retains an erased Throwable as its cause.
        // Evaluate the argument once, test the box, then read only the selected arm.
        val parent = ThrowableTypes.throwable
        types.remember(parent)
        return once(first, at) { value ->
            val typed = Unpack(value, OptionalType(parent), CastMode.SAFE)
            once(typed, at) { cause ->
                val text = OptionalType(TextType)
                val detail = Choice(listOf(
                    Equal(value, EmptyBox(value.type as DynamicType), true) to MakeOptional(text),
                    Equal(cause, MakeOptional(OptionalType(parent)), false) to MakeOptional(text, asText(value, raw)),
                    BooleanLiteral(true) to MakeOptional(text, exceptionText(RequirePresent(cause, checked = false), at)),
                ), text)
                NewException(type, detail, cause = CauseLink(cause, at))
            }
        }
    }
    val causeOnly = args.size == 1 && node.symbol.owner.parameters.singleOrNull()
        ?.type?.classOrNull?.owner?.let(types::isThrowable) == true
    val assertionCause = type == ThrowableTypes.assertion && args.size == 1 &&
        ((first.type as? OptionalType)?.payload ?: first.type) is ExceptionType
    if (causeOnly || assertionCause) {
        if (first === NullRef) return NewException(type, null)
        val nullable = OptionalType(ThrowableTypes.throwable)
        allocates = true
        return once(adapt(first, nullable), at) { parent ->
            val text = OptionalType(TextType)
            val message = Choice(listOf(
                Equal(parent, MakeOptional(nullable), false) to MakeOptional(text),
                BooleanLiteral(true) to MakeOptional(text, exceptionText(RequirePresent(parent, checked = false), at)),
            ), text)
            NewException(type, message, cause = CauseLink(parent, at))
        }
    }
    val message = when {
        first === NullRef -> null
        first.type == TextType || first.type == OptionalType(TextType) -> first
        type == ThrowableTypes.assertion && args.size == 1 -> asText(first, raw)
        else -> source.fail(node, "exception message must be a String or String?")
    }
    if (args.size == 1) return NewException(type, message)
    val second = args.getOrNull(1) ?: source.fail(node, "missing cause")
    if (args.size != 2 || node.symbol.owner.parameters[1].type.classOrNull?.owner?.let(types::isThrowable) != true)
        source.fail(node, "unsupported exception constructor")
    val parent = expression(second)
    if (parent === NullRef) return NewException(type, message)
    if (parent.type == Scalar.NEVER) return if (message == null) parent else Block(listOf(Evaluate(message)), parent)
    allocates = true
    return NewException(type, message, cause = CauseLink(adapt(parent, OptionalType(ThrowableTypes.throwable)), at))
}
