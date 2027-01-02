package org.kzig.ir

import org.kzig.core.SourceSpan

/** Stable built-in error numbers. Source-defined subtypes are local to this program. */
data class ExceptionType(override val name: String, val code: Int, val parent: ExceptionType? = null) : KType {
    fun extends(other: ExceptionType): Boolean = this == other || parent?.extends(other) == true
}

object ThrowableTypes {
    val throwable = ExceptionType("Throwable", 1)
    val exception = ExceptionType("Exception", 2, throwable)
    val runtime = ExceptionType("RuntimeException", 3, exception)
    val argument = ExceptionType("IllegalArgumentException", 4, runtime)
    val state = ExceptionType("IllegalStateException", 5, runtime)
    val arithmetic = ExceptionType("ArithmeticException", 6, runtime)
    val bounds = ExceptionType("IndexOutOfBoundsException", 7, runtime)
    val cast = ExceptionType("ClassCastException", 8, runtime)
    val error = ExceptionType("Error", 9, throwable)
    val memory = ExceptionType("OutOfMemoryError", 10, error)
    val nullPointer = ExceptionType("NullPointerException", 11, runtime)
    val arrayBounds = ExceptionType("ArrayIndexOutOfBoundsException", 12, bounds)
    val negativeSize = ExceptionType("NegativeArraySizeException", 13, runtime)
    val noSuchElement = ExceptionType("NoSuchElementException", 14, runtime)
    val numberFormat = ExceptionType("NumberFormatException", 15, argument)
    val eof = ExceptionType("ReadAfterEOFException", 16, runtime)
    val noWhen = ExceptionType("NoWhenBranchMatchedException", 17, runtime)
    val unsupported = ExceptionType("UnsupportedOperationException", 18, runtime)
    val assertion = ExceptionType("AssertionError", 19, error)
    val uninitialized = ExceptionType("UninitializedPropertyAccessException", 20, runtime)
    val concurrentModification = ExceptionType("ConcurrentModificationException", 21, runtime)
    val builtins = listOf(
        throwable, exception, runtime, argument, state, arithmetic, bounds, cast, error, memory,
        nullPointer, arrayBounds, negativeSize, noSuchElement, numberFormat, eof, noWhen, unsupported,
        assertion, uninitialized, concurrentModification,
    )
    fun builtin(name: String?): ExceptionType? {
        if (name == "java.util.NoSuchElementException" || name == "kotlin.collections.NoSuchElementException") return noSuchElement
        if (name == "java.util.ConcurrentModificationException") return concurrentModification
        if (name?.substringBeforeLast('.') !in setOf("java.lang", "kotlin")) return null
        return builtins.firstOrNull { it.name == name?.substringAfterLast('.') }
    }
}

data class DiagnosticFormat(val fragments: List<String>, val values: List<Expression>)
/** A non-literal cause needs an owned link in the current allocation scope. */
data class CauseLink(val value: Expression, val location: SourceSpan)
data class NewException(
    override val type: ExceptionType, val message: Expression?, val format: DiagnosticFormat? = null,
    val cause: CauseLink? = null,
) : Expression

data class ExceptionCause(val throwable: Expression) : Expression {
    override val type = OptionalType(ThrowableTypes.throwable)
}
/** K2 has proved the subtype on this path. All throwable views have the same representation. */
data class ExceptionView(val throwable: Expression, override val type: ExceptionType) : Expression

data class ExceptionName(val throwable: Expression, val separator: Boolean) : Expression {
    override val type = TextType
}

data class ExceptionMessage(val throwable: Expression, val materializeAt: SourceSpan? = null) : Expression {
    override val type = OptionalType(TextType)
}
data class Raise(val throwable: Expression, val location: SourceSpan? = null) : Expression { override val type = Scalar.NEVER }
data class Catch(val slot: Slot, val type: ExceptionType, val body: Expression)
data class Try(
    val body: Expression,
    val handlers: List<Catch>,
    val cleanup: List<Statement>,
    override val type: KType,
) : Expression

/** A finally that always transfers control discards the previous pending exit.
 * The checker and emitter must agree about that boundary. */
fun List<Statement>.terminates(): Boolean = when (val last = lastOrNull()) {
    is Return, is Jump -> true
    is Evaluate -> last.value.type == Scalar.NEVER
    is Branch -> last.arms.lastOrNull()?.first == BooleanLiteral(true) && last.arms.all { it.second.terminates() }
    else -> false
}
