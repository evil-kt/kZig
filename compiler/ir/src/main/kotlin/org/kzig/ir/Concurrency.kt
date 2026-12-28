package org.kzig.ir

import org.kzig.core.SourceSpan

/** Dedicated payload words are never read by ordinary field operations. */
enum class AtomicKind(val kotlinName: String, val scalar: Scalar) {
    INT("kotlin.concurrent.atomics.AtomicInt", Scalar.INT),
    LONG("kotlin.concurrent.atomics.AtomicLong", Scalar.LONG),
    BOOLEAN("kotlin.concurrent.atomics.AtomicBoolean", Scalar.BOOL),
}

enum class AtomicOp(val operands: Int) {
    LOAD(0), STORE(1), EXCHANGE(1), COMPARE_SET(2), COMPARE_EXCHANGE(2),
    FETCH_ADD(1), ADD_FETCH(1), PLUS_ASSIGN(1), MINUS_ASSIGN(1);

    fun result(kind: AtomicKind): Scalar = when (this) {
        STORE, PLUS_ASSIGN, MINUS_ASSIGN -> Scalar.UNIT
        COMPARE_SET -> Scalar.BOOL
        else -> kind.scalar
    }
}

data class AtomicAccess(
    val op: AtomicOp,
    val receiver: Expression,
    val operands: List<Expression>,
    val kind: AtomicKind,
    val location: SourceSpan,
) : Expression {
    override val type: Scalar get() = op.result(kind)
}

data class Synchronized(
    val lock: Expression,
    val body: Expression,
    val location: SourceSpan,
    override val type: KType,
) : Expression

data class ParallelInt(
    val count: Expression,
    val symbol: String,
    val captures: List<Read>,
    val location: SourceSpan,
) : Expression {
    override val type = SequenceType(Scalar.INT, SequenceKind.ARRAY)
}
