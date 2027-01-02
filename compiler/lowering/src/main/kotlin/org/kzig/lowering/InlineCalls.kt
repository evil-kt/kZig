@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.kzig.core.SourceInput
import org.kzig.ir.*

private fun IrValueParameter.functional(): Boolean {
    val name = type.classOrNull?.owner?.fqNameWhenAvailable?.asString() ?: return false
    return name.startsWith("kotlin.Function") && name.removePrefix("kotlin.Function").toIntOrNull() != null
}

private val knownScopes = mapOf(
    "kzig.GlobalMemory" to RegionKind.GLOBAL,
    "kzig.LocalMemory" to RegionKind.LOCAL,
    "kzig.SelfHostMemory" to RegionKind.MANUAL,
)

internal fun IrType.isScopeToken(): Boolean {
    val name = classOrNull?.owner?.fqNameWhenAvailable?.asString()
    return !isNullable() && (name == "kzig.MemoryScope" || name in knownScopes)
}

internal fun IrSimpleFunction.expandsAtCallSite(): Boolean =
    parent is IrFile && parameters.any { it.type.isScopeToken() || isInline && it.functional() }

/** Source-defined inline combinators. Keep each captured lexical environment
 * separate from substitutions and argument slots of the callee. No runtime
 * closure, function object or erased invocation is manufactured. */
internal class InlineCalls(private val body: Body) {
    private data class Environment(
        val source: SourceInput,
        val types: Map<IrTypeParameter, KType>,
        val slots: Map<IrValueSymbol, Slot>,
        val callbacks: Map<IrValueSymbol, Callback>,
        val templates: Set<IrSimpleFunction>,
        val scopes: Map<IrValueSymbol, RegionKind>,
    )
    private class Callback(val function: IrSimpleFunction, val environment: Environment)
    private val callbacks = mutableMapOf<IrValueSymbol, Callback>()
    private val active = mutableSetOf<IrSimpleFunction>()
    private val scopes = mutableMapOf<IrValueSymbol, RegionKind>()

    private class Result(val owner: IrSimpleFunction, val slot: Slot, val id: Int)
    private val results = ArrayDeque<Result>()
    private var nextResult = 0
    private val constructorExits = mutableMapOf<IrConstructor, Int>()

    fun constructorBody(ctor: IrConstructor, items: List<IrStatement>): List<Statement> {
        try {
            val statements = items.flatMap(body::statement)
            val id = constructorExits[ctor] ?: return statements
            return listOf(Evaluate(Block(statements, UnitValue, inlineTarget = id)))
        } finally {
            constructorExits.remove(ctor)
        }
    }

    // Bind an early return to the lexical expansion, even inside a nested
    // callback. The slot is a normal IR local so the lifetime, permission and
    // GC passes see every write, including a return crossing a finally block.
    fun localReturn(node: IrReturn): Expression {
        val ctor = node.returnTargetSymbol.owner as? IrConstructor
        if (ctor != null && ctor in body.expandingConstructors) {
            val id = constructorExits.getOrPut(ctor) { nextResult++ }
            val value = body.expression(node.value)
            val exit = Exit(Jump.Inline(id))
            return if (value == UnitValue) exit else Block(listOf(Evaluate(value)), exit)
        }
        val target = results.lastOrNull { it.owner.symbol == node.returnTargetSymbol }
            ?: body.source.fail(node, "unsupported non-local return")
        val slot = target.slot
        val value = body.adapt(body.expression(node.value), slot.type)
        if (value.type == Scalar.NEVER) return value
        slot.written = true
        if (value.restricted() && slot.type !is Scalar) slot.readOnly = true
        return Block(listOf(Assign(slot, value, body.source.at(node))), Exit(Jump.Inline(target.id)))
    }

    private fun expand(owner: IrSimpleFunction, items: List<IrStatement>, type: KType, concreteTail: Boolean = false): Expression {
        val at = body.source.at(owner)
        val slot = Slot(unique("kzc_result", body.names), type, mutable = true, source = at)
        val target = Result(owner, slot, nextResult++)
        results.addLast(target)
        val tail = try {
            val last = items.lastOrNull() as? IrReturn
            if (concreteTail && last != null && last.returnTargetSymbol == owner.symbol) {
                // Keep the declared join type whenever there is an early return.
                val prefix = items.dropLast(1).flatMap(body::statement)
                val value = body.expression(last.value)
                val result = if (slot.written) body.adapt(value, type) else value
                if (prefix.isEmpty()) result else Block(prefix, result)
            } else tailBlock(owner, items, type)
        } finally { results.removeLast() }
        if (!slot.written) return tail
        slot.read = true
        if (tail.restricted() && type !is Scalar) slot.readOnly = true
        val normal = if (tail.type == Scalar.NEVER) Evaluate(tail) else Assign(slot, tail, at)
        val block = Block(listOf(normal), UnitValue, inlineTarget = target.id)
        return Block(listOf(Let(slot, null), Evaluate(block)), Read(slot))
    }

    private fun save() = Environment(body.source, body.types.typeArguments, body.slots.toMap(), callbacks.toMap(), active.toSet(), scopes.toMap())

    private fun enter(env: Environment) {
        body.source = env.source
        body.types.typeArguments = env.types
        body.slots.clear()
        body.slots.putAll(env.slots)
        callbacks.clear()
        callbacks.putAll(env.callbacks)
        active.clear()
        active.addAll(env.templates)
        scopes.clear()
        scopes.putAll(env.scopes)
    }

    // Scope tokens are compile-time allocation choices, never values
    // materialized in the generated program.
    fun scope(value: IrExpression): RegionKind {
        val kind = when (value) {
            is IrGetObjectValue -> knownScopes[value.symbol.owner.fqNameWhenAvailable?.asString()]
            is IrGetValue -> scopes[value.symbol]
            is IrTypeOperatorCall if value.operator == IrTypeOperator.IMPLICIT_CAST -> scope(value.argument)
            else -> null
        }
        return kind ?: body.source.fail(value, "MemoryScope must be a known allocation target at the call site")
    }

    fun bindScope(local: IrVariable) {
        val initial = local.initializer
        if (local.isVar || initial == null) body.source.fail(local, "MemoryScope needs an immutable binding")
        scopes[local.symbol] = scope(initial)
    }

    /** Feed a forwarded callback into an intrinsic that iterates internally.
     * Each invocation uses the original source, substitutions and captures. */
    fun forwarded(raw: IrExpression?, concreteTail: Boolean = false): ((List<Expression>) -> Expression)? {
        val callback = (raw as? IrGetValue)?.let { callbacks[it.symbol] } ?: return null
        val target = callback.function
        return { values ->
            val previous = save()
            try {
                enter(callback.environment)
                val source = body.source
                if (target.parameters.size != values.size) source.fail(target, "wrong inline callback arity")
                val bindings = target.parameters.zip(values).map { (param, arg) ->
                    val type = body.types.resolve(param.type, source, param)
                    val value = body.adapt(arg, type)
                    val slot = Slot(unique("kzc_callback", body.names), type, source = source.at(param))
                    slot.readOnly = value.restricted()
                    if (type is RefType) slot.refSource = value
                    body.slots[param.symbol] = slot
                    Let(slot, value)
                }
                val result = body.types.resolve(target.returnType, source, target)
                val block = target.body as? IrBlockBody ?: source.fail(target, "missing callback body")
                Block(bindings, expand(target, block.statements, result, concreteTail), source.at(target),
                    inlineConstraints = body.types.constraints(target))
            } finally {
                enter(previous)
            }
        }
    }

    fun lower(node: IrCall): Expression? {
        val target = node.symbol.owner
        val callback = if (target.name.asString() == "invoke") {
            (node.arguments.firstOrNull() as? IrGetValue)?.let { callbacks[it.symbol] }
        } else null
        if (callback == null && !target.expandsAtCallSite()) return null
        val caller = body.source
        val types = body.types
        val callee = callback?.function ?: target
        val declaration = callback?.environment?.source ?: types.sourceOf(callee) ?: return null
        if (declaration.module == "<builtins>") return null
        if (callback == null) types.checkDeclaration(callee, caller.at(node), callee.name.asString())
        val original = save()
        try {
            val arguments = if (callback == null) node.arguments else node.arguments.drop(1)
            if (arguments.size != callee.parameters.size) caller.fail(node, "unsupported inline argument list")
            val result = types.resolve(node.type, caller, node)
            val supplied = node.typeArguments.map {
                types.resolve(it ?: caller.fail(node, "inline type argument required"), caller, node)
            }
            if (callback == null) types.rules.use(callee, supplied, caller.at(node), node.typeArguments, types.typeArguments)
            val values = mutableMapOf<Int, Expression>()
            val functions = mutableMapOf<Int, Callback>()
            val destinations = mutableMapOf<Int, RegionKind>()
            for ((i, raw) in arguments.withIndex()) {
                if (raw == null) continue
                if (callee.parameters[i].type.isScopeToken()) {
                    destinations[i] = scope(raw)
                } else if (callee.parameters[i].functional()) {
                    val forwarded = (raw as? IrGetValue)?.let { callbacks[it.symbol] }
                    functions[i] = forwarded ?: raw.lambdaFunction()?.let { Callback(it, original) }
                        ?: caller.fail(raw, "inline parameter requires a lambda or a forwarded inline parameter")
                } else {
                    values[i] = body.expression(raw)
                }
            }
            if (callback != null) enter(callback.environment) else {
                if (!active.add(callee)) caller.fail(node, "recursive inline expansion")
                body.source = declaration
                types.typeArguments = original.types + callee.typeParameters.zip(supplied)
            }
            val prefix = mutableListOf<Statement>()
            fun bind(i: Int, argument: Expression) {
                val parameter = callee.parameters[i]
                val type = types.resolve(parameter.type, declaration, parameter)
                val input = body.adapt(argument, type)
                val slot = Slot(unique("kzc_inline_$i", body.names), type, source = caller.at(node))
                slot.readOnly = input.restricted()
                if (type is RefType) slot.refSource = input
                body.slots[parameter.symbol] = slot
                prefix += Let(slot, input)
            }
            // K2 creates temporaries for source-ordered named arguments. Finish
            // explicit evaluation before the first default expression runs.
            values.forEach(::bind)
            for ((i, bound) in functions) callbacks[callee.parameters[i].symbol] = bound
            for ((i, destination) in destinations) scopes[callee.parameters[i].symbol] = destination
            for ((i, raw) in arguments.withIndex()) {
                if (raw != null) continue
                val param = callee.parameters[i]
                val fallback = param.defaultValue?.expression ?: caller.fail(node, "no default for ${param.name}")
                if (param.type.isScopeToken()) scopes[param.symbol] = scope(fallback)
                else if (param.functional()) {
                    val lambda = fallback.lambdaFunction() ?: declaration.fail(fallback, "expected an inline default lambda")
                    callbacks[param.symbol] = Callback(lambda, save())
                } else bind(i, body.expression(fallback))
            }
            val block = callee.body as? IrBlockBody ?: declaration.fail(callee, "inline body unavailable")
            val value = expand(callee, block.statements, result)
            return Block(prefix, value, caller.at(node), inlineConstraints = types.constraints(callee))
        } finally {
            enter(original)
        }
    }

    private fun tailBlock(owner: IrSimpleFunction, items: List<IrStatement>, type: KType): Expression {
        val last = items.lastOrNull() as? IrExpression
        if (last == null) return Block(items.flatMap(body::statement), UnitValue)
        val prefix = items.dropLast(1).flatMap(body::statement)
        val result = tail(owner, last, type)
        return if (prefix.isEmpty()) result else Block(prefix, result)
    }

    // A return from the inlined function in tail position becomes the
    // expression's value. A return targeting the outer caller still runs all
    // finally blocks and is propagated by the regular exit machinery.
    private fun tail(owner: IrSimpleFunction, raw: IrExpression, type: KType): Expression = when {
        raw is IrReturn && raw.returnTargetSymbol == owner.symbol -> body.adapt(body.expression(raw.value), type)
        raw is IrContainerExpression && raw.origin != IrStatementOrigin.FOR_LOOP -> tailBlock(owner, raw.statements, type)
        raw is IrTry -> {
            body.mayFail = true
            val first = tail(owner, raw.tryResult, type)
            val cases = raw.catches.map {
                val slot = body.bind(it.catchParameter)
                val target = slot.type as? ExceptionType ?: body.source.fail(it, "unsupported inline catch")
                Catch(slot, target, tail(owner, it.result, type))
            }
            Try(first, cases, raw.finallyExpression?.let(body::statement).orEmpty(), type)
        }
        raw is IrWhen && type != Scalar.UNIT -> Choice(raw.branches.map {
            body.expression(it.condition) to tail(owner, it.result, type)
        }, type)
        type == Scalar.UNIT && raw !is IrReturn && raw !is IrThrow -> Block(body.statement(raw), UnitValue)
        else -> body.adapt(body.expression(raw), type)
    }
}
