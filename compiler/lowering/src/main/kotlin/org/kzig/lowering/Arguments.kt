@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.kzig.ir.*

/** K2 has already captured reordered named arguments. With omitted arguments,
 * evaluate all explicit inputs once before evaluating any default expressions.
 * A default can use earlier parameters and the callee's private declarations. */
internal fun Body.arguments(node: IrFunctionAccessExpression, signatureGuard: Boolean = false, consume: (List<Expression>) -> Expression): Expression {
    if (signatureGuard) {
        if (node.arguments.last() != null) source.fail(node, "a Zig overload marker cannot be supplied explicitly")
        return consume(node.arguments.dropLast(1).map { expression(it ?: source.fail(node, "missing Zig argument")) })
    }
    val args = node.arguments.map { it?.let(::expression) }
    if (args.none { it == null }) return consume(args.filterNotNull())

    val target = node.symbol.owner
    val parameters = target.parameters
    if (args.size != parameters.size) source.fail(node, "unsupported argument shape for ${target.name}")
    val previous = parameters.associate { it.symbol to slots[it.symbol] }
    val caller = source
    val callerTypes = types.typeArguments
    val prefix = mutableListOf<Statement>()
    val bindings = arrayOfNulls<Expression>(parameters.size)
    fun bind(index: Int, value: Expression) {
        val param = parameters[index]
        val slot = Slot(unique("kzc_arg$index", names), value.type, source = caller.at(node))
        if (param.kind == IrParameterKind.DispatchReceiver && value.type is RecordType && !value.type.byReference &&
            value.stable()) slot.alias = value
        slot.read = value !== NullRef
        slot.readOnly = value.restricted()
        prefix += Let(slot, value)
        slots[param.symbol] = slot
        // Keep the null literal until the consumer supplies the target type.
        // A read of the untyped null slot would appear to be a Ref<Unit>.
        bindings[index] = if (value === NullRef) NullRef else Read(slot)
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
