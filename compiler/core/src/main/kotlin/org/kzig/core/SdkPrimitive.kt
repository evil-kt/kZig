package org.kzig.core

/** The only machine operations accepted as external declarations in Core.
 * Check the full ABI during SDK compilation, before publication. */
sealed interface SdkOperation
enum class StringOp : SdkOperation { FROM_CHARS }
enum class MachineOp : SdkOperation {
    POP, CLZ, CTZ, BITS, FROM_BITS, COMPARE,
    ABS, SIN, COS, TAN, ASIN, ACOS, ATAN, ATAN2, SINH, COSH, TANH, ASINH, ACOSH, ATANH,
    HYPOT, SQRT, CBRT, EXP, EXPM1, LN, LOG10, LOG2, LN1P, CEIL, FLOOR, TRUNCATE, POW, COPY_SIGN, NEXT,
}

data class SdkPrimitive(val op: SdkOperation, val args: List<String>, val result: String)

val SDK_PRIMITIVES: Map<String, SdkPrimitive> = buildMap {
    put("kotlin.text.kzFromChars", SdkPrimitive(StringOp.FROM_CHARS,
        listOf("kotlin.CharArray", "kotlin.Int", "kotlin.Int"), "kotlin.String"))
    for (bits in listOf(32, 64)) {
        val integer = if (bits == 32) "kotlin.Int" else "kotlin.Long"
        val float = if (bits == 32) "kotlin.Float" else "kotlin.Double"
        for (op in MachineOp.entries) {
            if (op == MachineOp.COMPARE) continue // emitted by compareTo, never an SDK hook
            val arity = when (op) {
                MachineOp.ATAN2, MachineOp.POW, MachineOp.HYPOT, MachineOp.NEXT, MachineOp.COPY_SIGN, MachineOp.COMPARE -> 2
                else -> 1
            }
            val input = when (op) {
                MachineOp.POP, MachineOp.CLZ, MachineOp.CTZ, MachineOp.FROM_BITS -> integer
                else -> float
            }
            val output = when (op) {
                MachineOp.POP, MachineOp.CLZ, MachineOp.CTZ, MachineOp.COMPARE -> "kotlin.Int"
                MachineOp.BITS -> integer
                else -> float
            }
            val root = when (op) {
                MachineOp.POP, MachineOp.CLZ, MachineOp.CTZ, MachineOp.BITS, MachineOp.FROM_BITS -> "kotlin"
                else -> "kotlin.math"
            }
            val name = op.name.lowercase().split('_').joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
            put("$root.kz$name$bits", SdkPrimitive(op, List(arity) { input }, output))
        }
    }
}
