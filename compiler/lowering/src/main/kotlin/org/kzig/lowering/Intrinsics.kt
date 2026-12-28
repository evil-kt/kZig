package org.kzig.lowering

import org.kzig.ir.*
import org.kzig.ir.Operator.*

private val operations = mapOf(
    "plus" to ADD, "minus" to SUBTRACT, "times" to MULTIPLY, "div" to DIVIDE, "rem" to REMAINDER,
    "and" to BIT_AND, "or" to BIT_OR, "xor" to BIT_XOR, "shl" to SHL, "shr" to SHR, "ushr" to USHR,
)
private val comparisons = mapOf(
    "kotlin.internal.ir.less" to LT, "kotlin.internal.ir.lessOrEqual" to LE,
    "kotlin.internal.ir.greater" to GT, "kotlin.internal.ir.greaterOrEqual" to GE,
)
private val operators = setOf("kotlin.Byte", "kotlin.Short", "kotlin.Int", "kotlin.Long",
    "kotlin.Char", "kotlin.Float", "kotlin.Double", "kotlin.Boolean") + unsignedNames.keys
private val equality = setOf("kotlin.internal.ir.EQEQ", "kotlin.internal.ir.ieee754equals",
    "kotlin.internal.ir.IEEE754_EQUALS", "kotlin.internal.ir.EQEQEQ")
private val conversions = mapOf(
    "toByte" to Scalar.BYTE, "toShort" to Scalar.SHORT, "toInt" to Scalar.INT, "toLong" to Scalar.LONG,
    "toUByte" to Scalar.UBYTE, "toUShort" to Scalar.USHORT, "toUInt" to Scalar.UINT, "toULong" to Scalar.ULONG,
    "toChar" to Scalar.CHAR, "toFloat" to Scalar.FLOAT, "toDouble" to Scalar.DOUBLE,
)

private fun Expression.asNumber(type: KType): Expression = if (this.type == type) this else Convert(this, type)

/** Only resolved kotlin.* operators reach this table. Never lower a user's
 * overload by spelling alone. Kotlin's result type determines the promotion. */
internal fun intrinsic(fq: String?, args: List<Expression>, result: () -> KType): Expression? {
    if (fq == null || args.any { it.type !is Scalar }) return null
    val x = args.firstOrNull() ?: return null
    if (args.size == 2) {
        val y = args.last()
        // K2 emits ieee754equals for statically floating arguments. EQEQ
        // through T must retain Any.equals semantics after specialization.
        if (fq == "kotlin.internal.ir.EQEQ" && x.type == y.type && x.type in setOf(Scalar.FLOAT, Scalar.DOUBLE)) {
            return Equal(x, y, false)
        }
        if (fq in equality && x.type == y.type) return Binary(EQ, x, y, Scalar.BOOL)
        if (x.type == y.type) comparisons[fq]?.let { return Binary(it, x, y, Scalar.BOOL) }
    }
    if (fq.substringBeforeLast('.') !in operators) return null
    val member = fq.substringAfterLast('.')
    if (args.size == 2) {
        val op = operations[member] ?: return null
        val y = args.last()
        val target = result() as? Scalar ?: return null
        if (op in setOf(SHL, SHR, USHR)) return Binary(op, x, y, target)
        val arithmetic = if (target == Scalar.CHAR) Scalar.INT else target
        return Binary(op, x.asNumber(arithmetic), y.asNumber(arithmetic), arithmetic).asNumber(target)
    }
    if (args.size != 1) return null
    conversions[member]?.let { return x.asNumber(it) }
    return when (member) {
        "not" -> Unary(UnaryOp.NOT, x, Scalar.BOOL)
        "unaryMinus" -> Unary(UnaryOp.NEGATE, x.asNumber(result()), result())
        "unaryPlus" -> x.asNumber(result())
        "inv" -> Unary(UnaryOp.INV, x, result())
        "inc", "dec" -> {
            val one = if (x.type == Scalar.INT) IntegerLiteral(1) else IntegerLiteral(1).asNumber(x.type)
            Binary(if (member == "inc") ADD else SUBTRACT, x, one, x.type)
        }
        else -> null
    }
}
