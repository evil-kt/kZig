package org.kzig.zig

import org.kzig.core.MachineOp.*
import org.kzig.ir.MachineCall
import org.kzig.ir.Scalar

/** Operands used more than once have already been evaluated left-to-right. */
internal fun machineCall(call: MachineCall, values: List<String>): String {
    val x = values[0]
    val args = values.joinToString(", ")
    val t = type(call.type)
    val math = "@import(\"std\").math"
    return when (call.op) {
        POP -> "@as(i32, @popCount($x))"
        CLZ -> "@as(i32, @clz($x))"
        CTZ -> "@as(i32, @ctz($x))"
        BITS, FROM_BITS -> "@as($t, @bitCast($x))"
        COMPARE -> {
            val y = values[1]
            val input = call.args.first().type
            if (input == Scalar.BOOL) return "(@as(i32, @intFromBool($x)) - @as(i32, @intFromBool($y)))"
            if (input == Scalar.CHAR) return "(@as(i32, $x) - @as(i32, $y))"
            if (!input.floating) return "@as(i32, if ($x < $y) -1 else if ($x > $y) 1 else 0)"
            val bits = if (input == Scalar.FLOAT) "i32" else "i64"
            // Kotlin compareTo orders -0 below +0 and all NaNs above infinity.
            val a = "@as($bits, @bitCast($x))"
            val b = "@as($bits, @bitCast($y))"
            "@as(i32, if ($x < $y) -1 else if ($x > $y) 1 " +
                "else if ($x != $x) (if ($y != $y) 0 else 1) else if ($y != $y) -1 " +
                "else if ($a == $b) 0 else if ($a < $b) -1 else 1)"
        }
        ABS, SIN, COS, TAN, SQRT, EXP, LOG10, LOG2, CEIL, FLOOR -> "@${call.op.name.lowercase()}($x)"
        LN -> "@log($x)"
        TRUNCATE -> "@trunc($x)"
        LN1P -> "$math.log1p($x)"
        POW -> "$math.pow($t, $args)"
        COPY_SIGN -> "$math.copysign($args)"
        NEXT -> "$math.nextAfter($t, $args)"
        ASIN, ACOS, ATAN, ATAN2, SINH, COSH, TANH, ASINH, ACOSH, ATANH, HYPOT, CBRT, EXPM1 ->
            "$math.${call.op.name.lowercase()}($args)"
    }
}
