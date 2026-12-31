package org.kzig.zig

import org.kzig.ir.*
import org.kzig.ir.Operator.*
import org.kzig.core.MachineOp.*
import org.kzig.zig.ZigNode.*

internal val KType.floating: Boolean get() = this == Scalar.FLOAT || this == Scalar.DOUBLE

internal val opText = mapOf(
    ADD to "+%", SUBTRACT to "-%", MULTIPLY to "*%",
    LT to "<", LE to "<=", GT to ">", GE to ">=", EQ to "==",
    BIT_AND to "&", BIT_OR to "|", BIT_XOR to "^",
)

internal fun AstBody.convert(e: Convert): ZigNode {
    val from = e.value.type as Scalar
    val to = e.type as Scalar
    if (from == to) return expression(e.value)
    if (to.floating) return cast(type(to), invoke(if (from.floating) "@floatCast" else "@floatFromInt", expression(e.value)))
    if (from.floating) return ordered(listOf(e.value), force = true) { (x) ->
        val dest = type(to)
        val converted = invoke("@intFromFloat", x)
        val zero = number("0")
        if (to.unsigned) {
            val high = if (to == Scalar.ULONG) "18446744073709551616" else (1L shl (to.bytes * 8)).toString()
            val math = Member(invoke("@import", Atom("\"std\"")), "math")
            val max = Invoke(Member(math, "maxInt"), listOf(Atom(dest)))
            cast(dest, Conditional(Prefix("!", Group(Infix(x, ">", zero))), zero,
                Conditional(Infix(x, ">=", number("$high.0")), max, converted)))
        } else {
            val wide = to == Scalar.LONG
            val bound = if (wide) "9223372036854775808" else "2147483648"
            val max = if (wide) Long.MAX_VALUE else Int.MAX_VALUE.toLong()
            cast(dest, Conditional(Infix(x, "!=", x), zero,
                Conditional(Infix(x, ">=", number("$bound.0")), number(max.toString()),
                    Conditional(Infix(x, "<=", number("-$bound.0")), number("-$bound"), converted))))
        }
    }
    val value = expression(e.value)
    val narrow = from.bytes > to.bytes
    val inner = if (narrow) invoke("@truncate", value) else value
    if (from.unsigned || to.unsigned) {
        val inputUnsigned = from.unsigned || from == Scalar.CHAR
        val outputUnsigned = to.unsigned || to == Scalar.CHAR
        if (inputUnsigned && !outputUnsigned && to.bytes > from.bytes) return cast(type(to), value)
        val carrier = (if (inputUnsigned) "u" else "i") + (to.bytes * 8)
        val widened = cast(carrier, inner)
        return if (inputUnsigned == outputUnsigned) widened else cast(type(to), invoke("@bitCast", widened))
    }
    if (from == Scalar.CHAR && to.bytes <= from.bytes) {
        val narrowed = if (narrow) cast("u${to.bytes * 8}", inner) else value
        return cast(type(to), invoke("@bitCast", narrowed))
    }
    if (to == Scalar.CHAR) return cast("u16", invoke("@bitCast", cast("i16", inner)))
    return cast(type(to), inner)
}

internal fun AstBody.machine(e: MachineCall, args: List<ZigNode>): ZigNode {
    val x = args.first()
    val t = type(e.type)
    fun math(method: String, values: List<ZigNode> = args): ZigNode =
        Invoke(Member(Member(invoke("@import", Atom("\"std\"")), "math"), method), values)
    return when (e.op) {
        POP -> cast("i32", invoke("@popCount", x))
        CLZ -> cast("i32", invoke("@clz", x))
        CTZ -> cast("i32", invoke("@ctz", x))
        BITS, FROM_BITS -> cast(t, invoke("@bitCast", x))
        ABS, SIN, COS, TAN, SQRT, EXP, LOG10, LOG2, CEIL, FLOOR -> invoke("@" + e.op.name.lowercase(), x)
        LN -> invoke("@log", x)
        TRUNCATE -> invoke("@trunc", x)
        LN1P -> math("log1p")
        POW -> math("pow", listOf(Atom(t)) + args)
        COPY_SIGN -> math("copysign")
        NEXT -> math("nextAfter", listOf(Atom(t)) + args)
        ASIN, ACOS, ATAN, ATAN2, SINH, COSH, TANH, ASINH, ACOSH, ATANH, HYPOT, CBRT, EXPM1 ->
            math(e.op.name.lowercase())
        COMPARE -> {
            val input = e.args.first().type
            val y = args[1]
            if (input == Scalar.BOOL || input == Scalar.CHAR) {
                fun int(v: ZigNode) = cast("i32", if (input == Scalar.BOOL) invoke("@intFromBool", v) else v)
                return Group(Infix(int(x), "-", int(y)))
            }
            val zero = number("0")
            val less = number("-1")
            val more = number("1")
            val tie = if (!input.floating) zero else {
                val bits = if (input == Scalar.FLOAT) "i32" else "i64"
                val a = cast(bits, invoke("@bitCast", x))
                val b = cast(bits, invoke("@bitCast", y))
                val byBits = Conditional(Infix(a, "==", b), zero, Conditional(Infix(a, "<", b), less, more))
                val nan = Infix(y, "!=", y)
                Conditional(Infix(x, "!=", x), Group(Conditional(nan, zero, more)), Conditional(nan, less, byBits))
            }
            cast("i32", Conditional(Infix(x, "<", y), less, Conditional(Infix(x, ">", y), more, tie)))
        }
    }
}

internal fun AstBody.binary(e: Binary, a: ZigNode, b: ZigNode): ZigNode {
    val op = e.op
    val t = e.left.type
    if (t == Scalar.BOOL && op != EQ) {
        val symbol = when (op) {
            BIT_AND -> "and"
            BIT_OR -> "or"
            BIT_XOR -> "!="
            else -> error("invalid Boolean operation $op")
        }
        return Group(Infix(a, symbol, b))
    }
    if (t.floating) return when (op) {
        DIVIDE -> Group(Infix(a, "/", b))
        REMAINDER -> invoke("@rem", a, b)
        else -> Group(Infix(a, opText.getValue(op).removeSuffix("%"), b))
    }
    val wide = t == Scalar.LONG || t == Scalar.ULONG
    return when (op) {
        DIVIDE, REMAINDER -> {
            val builtin = if (op == DIVIDE) "@divTrunc" else "@rem"
            val result = when {
                t.unsigned -> invoke(builtin, a, b)
                wide -> {
                    val min = number("-9223372036854775808")
                    val test = Infix(Infix(a, "==", min), "and", Infix(b, "==", number("-1")))
                    Conditional(test, cast("i64", if (op == DIVIDE) min else number("0")), invoke(builtin, a, b))
                }
                else -> cast("i32", invoke("@truncate", invoke(builtin, cast("i64", a), cast("i64", b))))
            }
            Group(Conditional(Infix(b, "==", number("0")), flow.fault(ThrowableTypes.arithmetic), result))
        }
        SHL, SHR, USHR -> {
            val bits = if (wide) 64 else 32
            val shift = cast(if (wide) "u6" else "u5", invoke("@truncate", cast("u32", invoke("@bitCast", b))))
            if (op == USHR) cast("i$bits", invoke("@bitCast", Infix(cast("u$bits", invoke("@bitCast", a)), ">>", shift)))
            else Group(Infix(a, if (op == SHL) "<<" else ">>", shift))
        }
        else -> Group(Infix(a, opText.getValue(op), b))
    }
}
