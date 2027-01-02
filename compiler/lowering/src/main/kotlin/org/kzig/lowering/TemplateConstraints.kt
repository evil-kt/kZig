@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.EffectConstraint.*
import org.kzig.ir.ThrowableTypes as Errors

/**
 * A template can have no instances and therefore no lowered body. Check
 * operations already decidable from resolved K2 symbols. Leave typed
 * operations (generic boxing, promotion), forwarded callbacks and symbolic scopes to
 * the regular pass on concrete instances. A successful scan is never proof.
 */
internal fun Types.checkTemplate(template: IrSimpleFunction) {
    val limits = constraints(template)
    if (limits.isEmpty()) return
    val active = mutableSetOf<Pair<IrSimpleFunction, AllocationKind>>()
    val checked = mutableSetOf<Pair<IrSimpleFunction, AllocationKind>>()
    val calls = mutableListOf<SourceSpan>()
    val handlers = mutableListOf<TemplateHandler>()
    fun inspect(fn: IrSimpleFunction, scope: AllocationKind) {
        val source = sourceOf(fn) ?: return
        val key = fn to scope
        if (source.module == "<builtins>" || handlers.isEmpty() && !checked.add(key) || !active.add(key)) return
        val scan = object : IrVisitorVoid() {
            private fun violation(e: IrElement, kind: EffectConstraint, detail: String, reason: String) {
                val site = limits.firstOrNull { it.kind == kind } ?: return
                val location = source.at(e)
                val primary = if (source.module == STDLIB_MODULE) calls.firstOrNull() ?: location else location
                throw CompilationError(Diagnostic(Stage.IR,
                    "violated @${site.kind.annotation} on ${site.name} ($detail): ${fn.name} -> $reason",
                    primary, related = (listOf(site.location, location) + calls).distinct() - primary))
            }

            private fun failure(e: IrElement, type: ExceptionType, reason: String, chain: Set<IrClass> = emptySet()) {
                for (handler in handlers.asReversed()) {
                    if (handler.overrideExit) return
                    val arm = handler.arms.firstOrNull { arm ->
                        val klass = arm.catchParameter.type.classOrNull?.owner
                        klass in chain || Errors.builtin(klass?.fqNameWhenAvailable?.asString())?.let(type::extends) == true
                    }
                    if (arm != null) {
                        handler.reached += arm
                        return
                    }
                }
                violation(e, NO_THROW, "uncaught ${chain.firstOrNull()?.name ?: type.name}", reason)
            }

            private fun allocate(e: IrElement, reason: String, where: AllocationKind = scope,
                                 error: ExceptionType = Errors.memory) {
                val site = limits.firstOrNull { it.kind.checkStorage(where) == ConstraintResult.VIOLATED }
                if (site != null) violation(e, site.kind, "allocation in $where", reason)
                failure(e, error, reason)
            }

            private fun intrinsic(e: IrCall, name: String) {
                if (name in blockingCalls) violation(e, NO_BLOCK, "potentially blocking operation", name)
                if (name.startsWith("kzig.GlobalMemory.") || name.startsWith("kzig.GlobalGC.")) {
                    violation(e, NO_SHARED, "access to GLOBAL storage", name)
                }
                when (name) {
                    "kotlin.io.print", "kotlin.io.println" -> {
                        allocate(e, "possible output buffer", AllocationKind.HOST)
                        failure(e, Errors.state, name)
                    }
                    "kotlin.io.readLine", "kotlin.io.readln", "kotlin.io.readlnOrNull" -> {
                        allocate(e, "UTF-8 decoding")
                        failure(e, Errors.state, name)
                        if (name == "kotlin.io.readln") failure(e, Errors.eof, name)
                    }
                    "kzig.SelfHostMemory.attach" -> allocate(e, "attached address descriptor", error = Errors.argument)
                    "kzig.readUtf8", "kzig.writeUtf8" -> {
                        allocate(e, "UTF-8 conversion")
                        failure(e, Errors.argument, name)
                    }
                    "kzig.GlobalMemory.root", "kzig.GlobalMemory.open" -> {
                        allocate(e, "global root descriptor", AllocationKind.LOCAL)
                        failure(e, Errors.state, name)
                    }
                    "kzig.GlobalMemory.weak", "kzig.GlobalMemory.openWeak" -> {
                        allocate(e, "weak root registration", AllocationKind.HOST)
                        failure(e, Errors.state, name)
                    }
                    "kzig.GlobalGC.collect" -> failure(e, Errors.memory, name)
                }
                val owner = name.substringBeforeLast('.')
                val operation = name.substringAfterLast('.')
                if ((operation == "div" || operation == "rem") && owner in integers &&
                    e.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() in integers) {
                    val divisor = (e.arguments.lastOrNull() as? IrConst)?.value as? Number
                    if ((divisor?.toLong() ?: 0L) == 0L) failure(e, Errors.arithmetic, "integer division")
                }
                if (owner in arrayClasses && (operation == "get" || operation == "set")) {
                    failure(e, Errors.arrayBounds, "collection index")
                }
            }

            private fun attempt(e: IrTry) {
                val replaces = e.finallyExpression.overridesExit()
                if (replaces) handlers += TemplateHandler(emptyList(), overrideExit = true)
                val handler = TemplateHandler(e.catches)
                handlers += handler
                e.tryResult.accept(this, null)
                handlers.removeLast()
                // Do not reject an uninstantiated template based on a
                // handler whose reachability depends on the supplied callback.
                for (arm in handler.reached) arm.result.accept(this, null)
                if (replaces) handlers.removeLast()
                e.finallyExpression?.accept(this, null)
            }

            override fun visitElement(element: IrElement) {
                when (element) {
                    is IrFunction -> return // a nested body runs only when invoked
                    is IrBlockBody -> return statements(element.statements)
                    is IrBlock -> return statements(element.statements)
                    is IrTry -> return attempt(element)
                    is IrThrow -> if (element.value is IrConstructorCall) {
                        val klass = element.value.type.classOrNull?.owner
                        val chain = generateSequence(klass) { it.superTypes.firstOrNull()?.classOrNull?.owner }.toSet()
                        val type = chain.firstNotNullOfOrNull { Errors.builtin(it.fqNameWhenAvailable?.asString()) }
                        if (type != null) failure(element, type, "throw ${klass?.name}", chain)
                    }
                    is IrWhen -> {
                        for (branch in element.branches) {
                            branch.condition.accept(this, null)
                            val test = (branch.condition as? IrConst)?.value
                            if (test != false) branch.result.accept(this, null)
                            if (test == true) break
                        }
                        return
                    }
                    is IrWhileLoop -> if ((element.condition as? IrConst)?.value == false) return
                    is IrVararg -> allocate(element, "vararg array storage")
                    is IrReturn -> if (element.returnTargetSymbol == fn.symbol &&
                        fn.returnType.classOrNull?.owner?.fqNameWhenAvailable?.asString() == "kotlin.Any") {
                        val type = element.value.type
                        val value = type.classOrNull?.owner
                        if (type.isPrimitiveType() || declarations[value]?.identity == false) {
                            allocate(element.value, "box ${value?.name}")
                        }
                    }
                    is IrConstructorCall -> {
                        val owner = element.symbol.owner.parentAsClass
                        val name = owner.fqNameWhenAvailable?.asString()
                        val last = element.arguments.lastOrNull()
                        if (last != null && !(last is IrConst && last.value == null) &&
                            Errors.builtin(name) != null &&
                            element.symbol.owner.parameters.lastOrNull()?.type?.classOrNull?.owner
                                ?.fqNameWhenAvailable?.asString() in setOf("kotlin.Throwable", "java.lang.Throwable")) {
                            allocate(element, "exception cause")
                        }
                        if (name in arrayClasses) {
                            allocate(element, "array storage")
                            val size = element.arguments.firstOrNull()
                            if (size != null && name !in listClasses && ((size as? IrConst)?.value as? Int ?: -1) < 0) {
                                failure(element, Errors.negativeSize, "invalid array length")
                            }
                        }
                        if (declarations[owner]?.identity == true) allocate(element, "new $name")
                    }
                    is IrStringConcatenation -> if (element.arguments.size > 1) allocate(element, "text CONCAT")
                    is IrCall -> {
                        val target = element.symbol.owner
                        val name = target.fqNameWhenAvailable?.asString()
                        if (name != null) intrinsic(element, name)
                        // An omitted vararg is materialized as an empty array by
                        // Body.arguments even though K2 emitted no IrVararg.
                        if (target.parameters.any { it.varargElementType != null && element.arguments[it.indexInParameters] == null }) {
                            allocate(element, "vararg array storage")
                        }
                        when {
                            name == "kzig.SelfHostMemory.alloc" -> {
                                allocate(element, "SelfHostMemory.alloc", AllocationKind.MANUAL)
                                // A fresh identity object is created in the manual cell.
                                val value = element.arguments.lastOrNull()
                                if (value is IrConstructorCall && declarations[value.symbol.owner.parentAsClass]?.identity == true) {
                                    value.acceptChildrenVoid(this)
                                    return
                                }
                            }
                            name == "kzig.arena" || name == "kzig.invoke" -> {
                                val receiver = element.arguments.firstOrNull() as? IrGetObjectValue
                                val domain = when {
                                    name == "kzig.arena" -> AllocationKind.REGION
                                    receiver?.symbol?.owner?.fqNameWhenAvailable?.asString() == "kzig.LocalMemory" -> AllocationKind.LOCAL
                                    receiver?.symbol?.owner?.fqNameWhenAvailable?.asString() == "kzig.GlobalMemory" -> AllocationKind.GLOBAL
                                    else -> AllocationKind.CURRENT
                                }
                                if (domain == AllocationKind.GLOBAL) {
                                    violation(element, NO_SHARED, "access to GLOBAL storage", "GlobalMemory")
                                }
                                element.arguments.lastOrNull().lambdaFunction()?.let { inspect(it, domain) }
                            }
                            name == "kotlin.synchronized" -> element.arguments.lastOrNull().lambdaFunction()?.let { inspect(it, scope) }
                            name == "kzig.parallelInt" -> {
                                allocate(element, "parallel result", AllocationKind.LOCAL)
                                failure(element, Errors.state, "worker start")
                                element.arguments.lastOrNull().lambdaFunction()?.let { inspect(it, AllocationKind.LOCAL) }
                            }
                            name in sequenceFactories || name == "kotlin.arrayOfNulls" ||
                                name == "kotlin.collections.List" || name == "kotlin.collections.MutableList" ->
                                allocate(element, "array storage")
                            name?.substringBeforeLast('.') == "kotlin.collections" &&
                                name.substringAfterLast('.') in materializedPipelines ->
                                allocate(element, "collection storage")
                            target.parent is IrFile -> {
                                calls += source.at(element)
                                inspect(target, scope)
                                calls.removeAt(calls.lastIndex)
                            }
                        }
                    }
                }
                element.acceptChildrenVoid(this)
            }

            private fun statements(body: List<IrElement>) {
                for (statement in body) {
                    statement.accept(this, null)
                    if (statement.overridesExit()) break
                }
            }
        }
        fn.body?.accept(scan, null)
        active.remove(key)
    }
    inspect(template, AllocationKind.CURRENT)
}

private class TemplateHandler(val arms: List<IrCatch>, val overrideExit: Boolean = false) {
    val reached = linkedSetOf<IrCatch>()
}

private fun IrElement?.overridesExit(): Boolean = when (this) {
    is IrReturn, is IrThrow, is IrBreakContinue -> true
    is IrBlock -> statements.any { it.overridesExit() }
    is IrWhen -> {
        val end = branches.indexOfFirst { (it.condition as? IrConst)?.value == true }
        end >= 0 && branches.take(end + 1).all {
            (it.condition as? IrConst)?.value == false || it.result.overridesExit()
        }
    }
    else -> false
}

private val listClasses = setOf("kotlin.collections.ArrayList", "java.util.ArrayList")
private val arrayClasses = listClasses + setOf("kotlin.Array", "kotlin.IntArray", "kotlin.LongArray", "kotlin.ShortArray",
    "kotlin.ByteArray", "kotlin.FloatArray", "kotlin.DoubleArray", "kotlin.BooleanArray", "kotlin.CharArray")

private val blockingCalls = setOf("kotlin.synchronized", "kzig.parallelInt", "kzig.LocalGC.collect", "kzig.GlobalGC.collect",
    "kotlin.io.print", "kotlin.io.println", "kotlin.io.readLine", "kotlin.io.readln", "kotlin.io.readlnOrNull")
private val integers = setOf("kotlin.Int", "kotlin.Long", "kotlin.UInt", "kotlin.ULong")
