@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrFieldSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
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

/** Fields assigned on every path up to the next statement. Writes
 * through another receiver must never publish an unfinished instance. */
private fun initializedBy(statement: IrStatement, self: IrValueSymbol): Set<IrFieldSymbol> {
    fun own(receiver: IrExpression?) = (receiver as? IrGetValue)?.symbol == self
    return when (statement) {
        is IrSetField -> if (own(statement.receiver)) setOf(statement.symbol) else emptySet()
        is IrCall -> {
            val property = statement.symbol.owner.correspondingPropertySymbol?.owner
            if (property?.setter == statement.symbol.owner && own(statement.arguments.firstOrNull()))
                setOfNotNull(property.backingField?.symbol) else emptySet()
        }
        is IrContainerExpression -> statement.statements.flatMapTo(mutableSetOf()) { initializedBy(it, self) }
        is IrWhen -> {
            val branches = statement.branches
            if ((branches.lastOrNull()?.condition as? IrConst)?.value != true) emptySet()
            else branches.map { initializedBy(it.result, self) }.reduce { a, b -> a intersect b }
        }
        else -> emptySet()
    }
}

/** Follow K2's resolved delegation edge, never reselect a target by name.
 * A this(...) call constructs exactly one receiver before the secondary
 * body runs. The final super(...) edge owns field and init-block evaluation. */
internal fun Body.construct(
    record: RecordType, ctor: IrConstructor, args: List<Expression>, at: IrElement,
): Expression {
    if (ctor.isPrimary) {
        if (record in types.initialized) return initialize(record, args, at)
        if (args.size != record.fields.size) source.fail(at, "unexpected constructor arguments for $record")
        return Construct(record, args.mapIndexed { i, arg -> stored(arg, record.fields[i].type, at) }, source.at(at))
    }
    if (!expandingConstructors.add(ctor)) source.fail(at, "recursive secondary construction of $record")
    val klass = ctor.parent as IrClass
    val self = klass.thisReceiver?.symbol ?: source.fail(at, "missing constructor receiver")
    val body = (ctor.body as? IrBlockBody)?.statements ?: source.fail(at, "missing secondary constructor body")
    // Named arguments may have been staged by K2 into a reordering block.
    val steps = body.flatMap { step ->
        if (step is IrContainerExpression && step.statements.lastOrNull() is IrDelegatingConstructorCall)
            step.statements else listOf(step)
    }
    val delegation = steps.filterIsInstance<IrDelegatingConstructorCall>().singleOrNull()
        ?: source.fail(at, "expected a constructor delegation")
    val index = steps.indexOf(delegation)
    val after = steps.drop(index + 1).filterNot { it is IrInstanceInitializerCall }
    val savedSource = source
    val savedTypes = types.typeArguments
    val saved = slots.toMap()
    val location = source.at(at)
    try {
        types.typeArguments = savedTypes + klass.typeParameters.zip(record.arguments)
        val statements = mutableListOf<Statement>()
        val parameters = mutableListOf<Slot>()
        for ((param, value) in ctor.parameters.zip(args)) {
            val type = types.resolve(param.type, savedSource, at)
            val slot = Slot(unique("kzc_input_${param.name}", names), type, source = location)
            statements += Let(slot, stored(value, type, at))
            parameters += slot
            slots[param.symbol] = slot
        }
        source = requireNotNull(types.sourceOf(ctor))
        statements += steps.take(index).flatMap(::statement)
        var prefix = 0
        val instance = if (delegation.symbol.owner.parent == klass) {
            arguments(delegation) { inputs -> construct(record, delegation.symbol.owner, inputs, delegation) }
        } else {
            // With no primary constructor, assignments to uninitialized val
            // fields belong to the root initializer. Publish the receiver as
            // soon as that prefix completes so the rest can call methods.
            val pending = klass.declarations.filterIsInstance<IrProperty>()
                .mapNotNull { it.backingField }.filter { it.initializer == null }.mapTo(mutableSetOf()) { it.symbol }
            for (block in klass.declarations.filterIsInstance<IrAnonymousInitializer>()) {
                for (statement in block.body.statements) pending.removeAll(initializedBy(statement, self))
            }
            while (pending.isNotEmpty() && prefix < after.size)
                pending.removeAll(initializedBy(after[prefix++], self))
            val fields = initialize(record, parameters.map { Read(it.also { slot -> slot.read = true }) },
                delegation, ctor, after.take(prefix))
            statements += fields.statements
            fields.value
        }
        val receiver = Slot(unique("kzc_instance", names), record, mutable = true, source = location)
        statements += Let(receiver, instance)
        slots[self] = receiver
        statements += inlineCalls.constructorBody(ctor, after.drop(prefix))
        return Block(statements, Read(receiver.also { it.read = true }))
    } finally {
        slots.clear()
        slots.putAll(saved)
        types.typeArguments = savedTypes
        source = savedSource
        expandingConstructors.remove(ctor)
    }
}

/** Evaluate constructor inputs once, then lower body properties and init
 * blocks in source order. Only completed objects enter the allocation graph. */
internal fun Body.initialize(
    record: RecordType, args: List<Expression>, at: IrElement,
    root: IrConstructor? = null, after: List<IrStatement> = emptyList(),
): Block {
    val klass = types.initialized.getValue(record)
    val self = klass.thisReceiver?.symbol ?: source.fail(at, "expected an instance receiver")
    if (self in construction) source.fail(at, "recursive initialization of $record")
    val constructor = root ?: klass.primaryConstructor ?: source.fail(at, "missing root constructor")
    val params = constructor.parameters.filter { it.kind == IrParameterKind.Regular }
    if (params.size != args.size) source.fail(at, "constructor arity mismatch")
    val previous = params.associate { it.symbol to slots[it.symbol] }
    val captured = source
    val previousTypes = types.typeArguments
    types.typeArguments = previousTypes + klass.typeParameters.zip(record.arguments)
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
                if (member.isFakeOverride || member.backingField == null) continue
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
        actions += after.flatMap(::statement)
        val values = record.fields.map { Read(fields.getValue(it.name)) }
        return Block(actions, Construct(record, values, location))
    } finally {
        source = captured
        types.typeArguments = previousTypes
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
