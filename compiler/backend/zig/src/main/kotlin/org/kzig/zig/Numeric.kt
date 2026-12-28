package org.kzig.zig

import org.kzig.ir.*
import org.kzig.ir.Operator.*

internal val KType.floating: Boolean get() = this == Scalar.FLOAT || this == Scalar.DOUBLE

internal fun numericLiteral(e: Literal): String = when (val value = e.value) {
    is Double -> "@as(f64, @bitCast(@as(u64, 0x${value.toRawBits().toULong().toString(16)})))"
    is Float -> "@as(f32, @bitCast(@as(u32, 0x${value.toRawBits().toUInt().toString(16)})))"
    else -> "@as(${type(e.type)}, ${(value as? Char)?.code ?: value})"
}

internal fun castNumber(value: String, from: Scalar, to: Scalar): String {
    if (from == to) return value
    val destination = type(to)
    if (to.floating) {
        val operation = if (from.floating) "@floatCast" else "@floatFromInt"
        return "@as($destination, $operation($value))"
    }
    if (from.floating) {
        // Kotlin narrows floating-point values by truncation toward zero,
        // saturating infinities and returning 0 for NaN.
        if (to.unsigned) {
            val limit = if (to == Scalar.ULONG) "18446744073709551616" else (1L shl (to.bytes * 8)).toString()
            return "@as($destination, if (!($value > 0)) 0 else if ($value >= $limit.0) " +
                "@import(\"std\").math.maxInt($destination) else @intFromFloat($value))"
        }
        val wide = to == Scalar.LONG
        val bound = if (wide) "9223372036854775808" else "2147483648"
        val max = if (wide) Long.MAX_VALUE else Int.MAX_VALUE.toLong()
        return "@as($destination, if ($value != $value) 0 else if ($value >= $bound.0) $max " +
            "else if ($value <= -$bound.0) -$bound else @intFromFloat($value))"
    }
    val narrowing = from.bytes > to.bytes
    if (from.unsigned || to.unsigned) {
        val inputUnsigned = from.unsigned || from == Scalar.CHAR
        val resultUnsigned = to.unsigned || to == Scalar.CHAR
        if (inputUnsigned && !resultUnsigned && to.bytes > from.bytes) return "@as($destination, $value)"
        val carrier = (if (inputUnsigned) "u" else "i") + (8 * to.bytes)
        val inner = if (narrowing) "@truncate($value)" else value
        val widened = "@as($carrier, $inner)"
        return if (inputUnsigned == resultUnsigned) widened else "@as($destination, @bitCast($widened))"
    }
    if (from == Scalar.CHAR && to.bytes <= from.bytes) {
        val narrowed = if (narrowing) "@as(u${to.bytes * 8}, @truncate($value))" else value
        return "@as($destination, @bitCast($narrowed))"
    }
    if (to == Scalar.CHAR) {
        val signed = if (narrowing) "@as(i16, @truncate($value))" else "@as(i16, $value)"
        return "@as(u16, @bitCast($signed))"
    }
    val converted = if (narrowing) "@truncate($value)" else value
    return "@as($destination, $converted)"
}

private val opText = mapOf(
    ADD to "+%", SUBTRACT to "-%", MULTIPLY to "*%",
    LT to "<", LE to "<=", GT to ">", GE to ">=", EQ to "==",
    BIT_AND to "&", BIT_OR to "|", BIT_XOR to "^",
)

internal fun binary(e: Binary, a: String, b: String, flow: ControlFlow): String {
    val op = e.op
    if (e.left.type == Scalar.BOOL && op != EQ) {
        val symbol = when (op) {
            BIT_AND -> "and"
            BIT_OR -> "or"
            BIT_XOR -> "!="
            else -> error("invalid Boolean operation $op")
        }
        return "($a $symbol $b)"
    }
    if (e.left.type.floating) {
        if (op == DIVIDE) return "($a / $b)"
        if (op == REMAINDER) return "@rem($a, $b)"
        return "($a ${opText.getValue(op).removeSuffix("%")} $b)"
    }
    val wide = e.left.type == Scalar.LONG || e.left.type == Scalar.ULONG
    return when (op) {
        DIVIDE, REMAINDER -> {
            val fn = if (op == DIVIDE) "@divTrunc" else "@rem"
            val result = if (e.left.type.unsigned) "$fn($a, $b)" else if (wide) {
                val overflow = if (op == DIVIDE) "-9223372036854775808" else "0"
                "if ($a == -9223372036854775808 and $b == -1) @as(i64, $overflow) else $fn($a, $b)"
            } else "@as(i32, @truncate($fn(@as(i64, $a), @as(i64, $b))))"
            "(if ($b == 0) ${flow.fault(ThrowableTypes.arithmetic)} else $result)"
        }
        SHL, SHR, USHR -> {
            val bits = if (wide) 64 else 32
            val count = if (wide) "u6" else "u5"
            val shift = "@as($count, @truncate(@as(u32, @bitCast($b))))"
            when (op) {
                SHL -> "($a << $shift)"
                SHR -> "($a >> $shift)"
                else -> "@as(i$bits, @bitCast(@as(u$bits, @bitCast($a)) >> $shift))"
            }
        }
        else -> "($a ${opText.getValue(op)} $b)"
    }
}
