@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.kzig.ir.*

/** K2 has already captured reordered named arguments. With omitted arguments,
 * evaluate all explicit inputs once before evaluating any default expressions.
 * A default can use earlier parameters and the callee's private declarations. */
internal fun Body.arguments(node: IrFunctionAccessExpression, consume: (List<Expression>) -> Expression): Expression {
    val args = node.arguments.map { it?.let(::expression) }
    if (args.none { it == null }) return consume(args.filterNotNull())

    val target = node.symbol.owner
    val parameters = target.parameters
    if (args.size != parameters.size) source.fail(node, "unsupported argument shape for ${target.name}")
    val previous = parameters.associate { it.symbol to slots[it.symbol] }
    val caller = source
    val callerTypes = types.typeArguments
    val prefix = mutableListOf<Statement>()
    val bindings = arrayOfNulls<Read>(parameters.size)
    fun bind(index: Int, value: Expression) {
        val param = parameters[index]
        val slot = Slot(unique("kzc_arg$index", names), value.type, source = caller.at(node))
        if (param.kind == IrParameterKind.DispatchReceiver && value.type is RecordType && !value.type.byReference &&
            value.stable()) slot.alias = value
        slot.read = true
        slot.readOnly = value.restricted()
        prefix += Let(slot, value)
        slots[param.symbol] = slot
        bindings[index] = Read(slot)
    }
    try {
        for ((i, argument) in args.withIndex()) if (argument != null) bind(i, argument)
        if (target is IrSimpleFunction && target.typeParameters.isNotEmpty()) {
            // Default expressions belong to the callee, including the element
            // type of an extension receiver such as Array<T>.copyInto.
            val supplied = node.typeArguments.map {
                types.resolve(it ?: caller.fail(node, "expected a concrete type"), caller, node)
            }
            types.typeArguments = callerTypes + target.typeParameters.zip(supplied)
        }
        for ((i, param) in parameters.withIndex()) {
            if (args[i] != null) continue
            if (param.varargElementType != null) {
                val type = types.resolve(param.type, caller, node) as? SequenceType
                    ?: caller.fail(node, "unsupported vararg type")
                allocates = true
                bind(i, NewSequence(type, IntegerLiteral(0), caller.at(node), elements = emptyList()))
                continue
            }
            val default = param.defaultValue?.expression ?: caller.fail(node, "no default for ${param.name}")
            if (!expandingDefaults.add(param)) caller.fail(node, "recursive default argument ${param.name}")
            try {
                source = types.sourceOf(target) ?: caller
                bind(i, expression(default))
            } finally {
                expandingDefaults.remove(param)
                source = caller
            }
        }
    } finally {
        types.typeArguments = callerTypes
        for ((symbol, value) in previous) {
            if (value == null) slots.remove(symbol) else slots[symbol] = value
        }
    }
    return Block(prefix, consume(bindings.requireNoNulls().toList()))
}
