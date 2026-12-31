@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.kzig.ir.*

/** Initializers are inlined into the caller by initialize(). An ordinary
 * scalar property does not require a separate discovery wave. Leave nested
 * construction, implicit defaults and indirect template expansion to Body. */
internal fun IrClass.initializerMayExpand(): Boolean {
    var open = false
    val visitor = object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (open) return
            val type = when (element) {
                is IrVariable -> element.type
                is IrTypeOperatorCall -> element.typeOperand
                is IrExpression -> element.type
                else -> null
            }
            open = (type is IrSimpleType && type.arguments.isNotEmpty()) || when (element) {
                is IrConstructorCall, is IrFunction -> true
                is IrCall -> element.symbol.owner.typeParameters.isNotEmpty() ||
                    element.symbol.owner.expandsAtCallSite() || element.arguments.any { it == null }
                else -> false
            }
            if (!open) element.acceptChildrenVoid(this)
        }
    }
    for (member in declarations) {
        when (member) {
            is IrProperty -> if (!member.isFakeOverride) member.backingField?.initializer?.accept(visitor, null)
            is IrAnonymousInitializer -> member.body.accept(visitor, null)
            else -> Unit
        }
        if (open) return true
    }
    return false
}

internal fun Body.initializing(receiver: IrExpression?, name: String): Slot? {
    val symbol = (receiver as? IrGetValue)?.symbol ?: return null
    val initialized = construction[symbol] ?: return null
    return initialized[name] ?: source.fail(receiver, "field '$name' is not initialized")
}

/** Evaluate constructor inputs once, then lower body properties and init
 * blocks in source order. Only completed objects enter the allocation graph. */
internal fun Body.initialize(record: RecordType, args: List<Expression>, at: IrExpression): Expression {
    val klass = types.initialized.getValue(record)
    val self = klass.thisReceiver?.symbol ?: source.fail(at, "expected an instance receiver")
    if (self in construction) source.fail(at, "recursive initialization of $record")
    val constructor = klass.primaryConstructor!!
    val params = constructor.parameters.filter { it.kind == IrParameterKind.Regular }
    if (params.size != args.size) source.fail(at, "constructor arity mismatch")
    val previous = params.associate { it.symbol to slots[it.symbol] }
    val captured = source
    val location = source.at(at)
    val actions = mutableListOf<Statement>()
    val fields = mutableMapOf<String, Slot>()
    construction[self] = fields
    try {
        for ((i, param) in params.withIndex()) {
            val arg = args[i]
            val slot = Slot(unique("kzc_input_$i", names), arg.type, source = location)
            slot.readOnly = arg.restricted()
            slots[param.symbol] = slot
            actions += Let(slot, arg)
        }
        source = requireNotNull(types.sourceOf(klass))
        val members = klass.declarations.sortedBy { it.startOffset }
        for (member in members) when (member) {
            is IrProperty -> {
                if (member.isFakeOverride) continue
                val field = record.fields.first { it.name == member.name.asString() }
                val input = member.backingField?.initializer?.expression
                val value = input?.let { stored(expression(it), field.type, it) }
                val slot = Slot(unique("kzc_${field.name}", names), field.type, mutable = true, source = field.source)
                slot.read = true
                fields[field.name] = slot
                actions += Let(slot, value)
            }
            is IrAnonymousInitializer -> {
                if (member.isStatic) source.fail(member, "static initialization not supported")
                actions += member.body.statements.flatMap(::statement)
            }
            else -> Unit
        }
        val values = record.fields.map { Read(fields.getValue(it.name)) }
        return Block(actions, Construct(record, values, location))
    } finally {
        source = captured
        construction.remove(self)
        for ((param, prior) in previous) {
            if (prior == null) slots.remove(param) else slots[param] = prior
        }
    }
}

internal fun Body.copyWithInitializer(receiver: Expression, record: RecordType, call: IrCall): Expression {
    val slot = Slot(unique("kzc_original", names), record, source = source.at(call))
    slot.readOnly = receiver.restricted()
    val args = record.dataFields.mapIndexed { i, field ->
        val explicit = call.arguments[i + 1]
        if (explicit != null) stored(expression(explicit), field.type, explicit)
        else GetField(field, Read(slot.also { it.read = true }))
    }
    return Block(listOf(Let(slot, receiver)), initialize(record, args, call))
}
