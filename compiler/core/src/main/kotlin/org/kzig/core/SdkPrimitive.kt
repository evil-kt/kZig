package org.kzig.core

/** Builtins and std.math need concrete overloads for K2. The comparison
 * operation belongs to Kotlin compareTo and is never exposed as a Zig API. */
sealed interface MachineOp : ZigTarget {
    data class Builtin(val name: String, val castResult: Boolean) : MachineOp
    data class Math(val name: String, val explicitType: Boolean) : MachineOp
    data object Compare : MachineOp
}

val zigIntrinsics: List<ZigHeader> = buildList {
    val builtins = mutableListOf<ZigFunction>()
    val math = mutableListOf<ZigFunction>()
    for ((integer, float) in listOf("Int" to "Float", "Long" to "Double")) {
        fun builtin(name: String, input: String = float, output: String = float, cast: Boolean = false) {
            builtins += ZigFunction(name, listOf("x" to input), output, MachineOp.Builtin(name, cast))
        }
        fun mathFn(name: String, parameters: String = "x", explicitType: Boolean = false) {
            math += ZigFunction(name, parameters.map { it.toString() to float }, float, MachineOp.Math(name, explicitType))
        }
        for (name in listOf("popCount", "clz", "ctz")) builtin(name, integer, "Int", cast = true)
        builtin("bitCast", float, integer, cast = true)
        builtin("bitCast", integer, float, cast = true)
        for (name in listOf("abs", "sin", "cos", "tan", "sqrt", "exp", "log", "log10", "log2", "ceil", "floor", "trunc"))
            builtin(name)
        for (name in listOf("asin", "acos", "atan")) mathFn(name)
        mathFn("atan2", "yx")
        for (name in listOf("sinh", "cosh", "tanh", "asinh", "acosh", "atanh")) mathFn(name)
        mathFn("hypot", "xy")
        for (name in listOf("cbrt", "expm1", "log1p")) mathFn(name)
        mathFn("pow", "xy", explicitType = true)
        mathFn("copysign", "xy")
        if (float == "Double") mathFn("nextAfter", "xy", explicitType = true)
    }
    add(ZigHeader("zig.builtin", builtins))
    add(ZigHeader("zig.std.math", math))
}
