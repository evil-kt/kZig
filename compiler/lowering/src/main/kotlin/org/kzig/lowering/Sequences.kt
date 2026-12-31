@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.kzig.core.*
import org.kzig.ir.*

internal fun Body.newSequence(node: IrFunctionAccessExpression, type: SequenceType): Expression {
    val args = node.arguments
    val size = args.firstOrNull()?.let(::expression) ?: IntegerLiteral(0)
    if (type.kind == SequenceKind.ARRAY_LIST && size.type is SequenceType && args.size == 1) {
        val input = size.type as SequenceType
        if (type.element != input.element || input.projectsElements) source.fail(node, "incompatible list element layout")
        return SequenceCall(SequenceOp.COPY, source.at(node), listOf(size), type)
    }
    if (size.type != Scalar.INT) source.fail(node, "sequence size must be Int")
    val init = args.getOrNull(1).lambdaFunction()
    if (init == null) {
        if (type.kind == SequenceKind.ARRAY && type.element !is Scalar) source.fail(node, "array initializer required")
        return NewSequence(type, size, source.at(node))
    }
    val param = init.parameters.single()
    val slot = Slot(unique(param.name.asString(), names), Scalar.INT)
    slots[param.symbol] = slot
    val body = (init.body as? IrBlockBody)?.statements ?: source.fail(init, "missing initializer")
    val ret = body.lastOrNull() as? IrReturn ?: source.fail(init, "expected array element result")
    val prefix = body.dropLast(1).flatMap(::statement)
    val value = stored(expression(ret.value), type.element, ret.value)
    return NewSequence(type, size, source.at(node), index = slot, initializer = if (prefix.isEmpty()) value else Block(prefix, value))
}

internal fun Body.sequence(node: IrCall, fq: String?): Expression? {
    if (fq in rangeContains) {
        val range = node.arguments.firstOrNull() as? IrCall
        val constructor = range?.symbol?.owner?.fqNameWhenAvailable?.asString()
        if (range != null && constructor in orderedRanges) {
            // Evaluate the receiver bounds and the tested value once, in
            // Kotlin call order. No range object is needed for membership.
            val start = expression(range.arguments[0] ?: source.fail(node, "missing start"))
            val end = expression(range.arguments[1] ?: source.fail(node, "missing end"))
            val item = expression(node.arguments[1] ?: source.fail(node, "missing operand"))
            if (start.type !in setOf(Scalar.INT, Scalar.LONG, Scalar.CHAR) ||
                end.type != start.type || item.type != start.type) source.fail(node, "mixed range membership types")
            val bindings = listOf(start, end, item).map { value ->
                Let(temporary("bound", value.type, source.at(node)), value)
            }
            val (low, high, index) = bindings.map { it.slot.use() }
            val upper = if (constructor!!.endsWith(".rangeTo")) Operator.LE else Operator.LT
            return Block(bindings, Choice(listOf(
                Binary(Operator.GE, index, low, Scalar.BOOL) to Binary(upper, index, high, Scalar.BOOL),
                BooleanLiteral(true) to BooleanLiteral(false),
            ), Scalar.BOOL))
        }
        val indices = node.arguments.firstOrNull() as? IrCall
        if (indices?.symbol?.owner?.fqNameWhenAvailable?.asString() in indexRanges) {
            val plan = iteration(requireNotNull(indices))
            val value = expression(node.arguments[1] ?: source.fail(node, "missing index"))
            if (value.type != Scalar.INT) source.fail(node, "index must be an Int")
            val index = temporary("index", Scalar.INT, source.at(node))
            val valid = Binary(Operator.GE, index.use(), IntegerLiteral(0), Scalar.BOOL)
            val within = Binary(Operator.LT, index.use(), plan.last, Scalar.BOOL)
            return Block(plan.prefix + Let(index, value), Choice(listOf(
                valid to within, BooleanLiteral(true) to BooleanLiteral(false),
            ), Scalar.BOOL))
        }
    }
    if (fq == "kotlin.arrayOfNulls") {
        val type = types.resolve(node.type, source, node) as SequenceType
        val size = expression(node.arguments.single() ?: source.fail(node, "missing array length"))
        if (size.type != Scalar.INT) source.fail(node, "array length must be Int")
        allocates = true
        return NewSequence(type, size, source.at(node), initializer = stored(NullRef, type.element, node))
    }
    if (fq == "kotlin.collections.List" || fq == "kotlin.collections.MutableList") {
        val type = types.resolve(node.type, source, node) as SequenceType
        allocates = true
        return newSequence(node, type)
    }
    if (fq in scopeFunctions) return scopeFunction(node, fq!!.substringAfterLast('.'))
    if (fq?.substringBeforeLast('.') == "kotlin.collections" && fq.substringAfterLast('.') in pipelines) {
        return pipeline(node, fq.substringAfterLast('.'))
    }
    if (fq == "kotlin.collections.plusAssign") {
        val dest = expression(node.arguments[0] ?: source.fail(node, "missing collection"))
        val type = dest.type as? SequenceType ?: source.fail(node, "unsupported plusAssign receiver")
        if (dest.restricted()) source.fail(node, "cannot mutate a read-only collection")
        val item = expression(node.arguments[1] ?: source.fail(node, "missing element"))
        if (item.type is SequenceType && item.type != type.element) source.fail(node, "bulk plusAssign not supported")
        mayFail = true
        return Block(listOf(Evaluate(addTo(dest, stored(item, type.element, node), node))), UnitValue)
    }
    if (fq in sequenceFactories) {
        val type = types.resolve(node.type, source, node) as? SequenceType ?: return null
        val values = node.arguments.filterNotNull().flatMap { arg ->
            if (arg is IrVararg) arg.elements.map {
                expression(it as? IrExpression ?: source.fail(arg, "array spread not supported"))
            } else listOf(expression(arg))
        }
        allocates = true
        return NewSequence(type, IntegerLiteral(values.size), source.at(node), elements = values.map { stored(it, type.element, node) })
    }
    val owner = fq?.substringBeforeLast('.') ?: return null
    if (owner in iteratorInterfaces || owner in primitiveIterators) return iteratorAction(node, fq.substringAfterLast('.'))
    if (owner !in sequenceOwners && fq !in sequenceExtensions) return null
    val receiver = node.arguments.firstOrNull() ?: return null
    // A smart cast to Collection<*> hides the source type argument in
    // K2, but size and emptiness still read the original backing layout.
    val star = (receiver.type as? IrSimpleType)?.arguments?.singleOrNull() is IrStarProjection
    val view = if (star) expression(receiver) else null
    val type = (view?.type ?: types.resolve(receiver.type, source, receiver)) as? SequenceType ?: return null
    val member = fq.substringAfterLast('.')
    if (star && member !in setOf("<get-size>", "isEmpty")) source.fail(node, "unsupported star-projected sequence read")
    when (member) {
        "iterator", "listIterator" -> return createIterator(node, receiver, type)
        "isEmpty" -> return Binary(Operator.EQ, SequenceCall(SequenceOp.SIZE, source.at(node),
            listOf(view ?: expression(receiver)), Scalar.INT), IntegerLiteral(0), Scalar.BOOL)
        "indexOf", "lastIndexOf", "contains" -> return listIndex(node, receiver, type, member)
    }
    val kind = when (member) {
        "get" -> SequenceOp.GET
        "set" -> if (type.kind == SequenceKind.ARRAY) SequenceOp.SET else SequenceOp.REPLACE
        "add" -> SequenceOp.ADD
        "<get-size>" -> SequenceOp.SIZE
        "asReversed" -> SequenceOp.REVERSE
        "copyOf", "toTypedArray", "toIntArray", "toByteArray", "toLongArray", "toShortArray", "toCharArray",
        "toDoubleArray", "toFloatArray", "toBooleanArray" -> SequenceOp.COPY
        "elementStride" -> SequenceOp.STRIDE
        else -> return null
    }
    val count = when (kind) {
        SequenceOp.GET, SequenceOp.ADD -> 2
        SequenceOp.SET, SequenceOp.REPLACE -> 3
        else -> 1
    }
    if (node.arguments.size != count) source.fail(node, "unsupported overload of $fq")
    val args = node.arguments.mapIndexed { index, item ->
        val value = if (index == 0 && view != null) view else expression(item ?: source.fail(node, "missing argument"))
        if (index == 2 || (kind == SequenceOp.ADD && index == 1)) stored(value, type.element, node) else value
    }
    if (kind in setOf(SequenceOp.ADD, SequenceOp.SET, SequenceOp.REPLACE) && args.first().restricted()) {
        source.fail(node, "cannot mutate a read-only collection")
    }
    if (kind in setOf(SequenceOp.GET, SequenceOp.SET, SequenceOp.REPLACE, SequenceOp.ADD)) mayFail = true
    if (kind == SequenceOp.GET && type.projectsElements) allocates = true
    val result = when (kind) {
        SequenceOp.GET, SequenceOp.REPLACE -> type.element
        SequenceOp.SET -> Scalar.UNIT
        SequenceOp.ADD -> Scalar.BOOL
        SequenceOp.SIZE, SequenceOp.STRIDE -> Scalar.INT
        SequenceOp.REVERSE, SequenceOp.COPY -> {
            allocates = true
            types.resolve(node.type, source, node)
        }
    }
    if (kind == SequenceOp.COPY && (type.projectsElements || (result as? SequenceType)?.element != type.element)) {
        source.fail(node, "array copy requires the same concrete element representation")
    }
    return SequenceCall(kind, source.at(node), args, result)
}

internal val sequenceFactories = setOf("kotlin.arrayOf", "kotlin.intArrayOf", "kotlin.byteArrayOf", "kotlin.longArrayOf",
    "kotlin.charArrayOf", "kotlin.booleanArrayOf", "kotlin.floatArrayOf", "kotlin.doubleArrayOf", "kotlin.shortArrayOf",
    "kotlin.collections.listOf", "kotlin.collections.mutableListOf", "kotlin.collections.arrayListOf", "kotlin.emptyArray",
    "kotlin.collections.emptyList")
private val sequenceExtensions = setOf("kzig.elementStride", "kotlin.collections.asReversed", "kotlin.collections.copyOf") +
    listOf("Typed", "Int", "Long", "Short", "Byte", "Char", "Float", "Double", "Boolean").map { "kotlin.collections.to${it}Array" }
private val sequenceOwners = setOf("kotlin.Array", "kotlin.IntArray", "kotlin.ByteArray", "kotlin.LongArray", "kotlin.CharArray",
    "kotlin.BooleanArray", "kotlin.ShortArray", "kotlin.FloatArray", "kotlin.DoubleArray", "kotlin.collections.ArrayList",
    "java.util.ArrayList", "kotlin.collections.Iterable", "kotlin.collections.List", "kotlin.collections.MutableList", "kotlin.collections.Collection",
    "kotlin.collections.MutableCollection", "kotlin.enums.EnumEntries")

private val scopeFunctions = setOf("kotlin.let", "kotlin.run", "kotlin.also", "kotlin.apply", "kotlin.with")
internal val materializedPipelines = setOf("filter", "filterNot", "map", "mapIndexed")
private val pipelines = materializedPipelines + setOf("forEach", "forEachIndexed",
    "sum", "sumOf", "count", "any", "all", "none", "fold", "first", "last", "isNotEmpty", "isEmpty")
private val rangeContains = setOf("kotlin.ranges.IntRange.contains", "kotlin.ranges.CharRange.contains",
    "kotlin.ranges.LongRange.contains", "kotlin.ranges.contains")
private val orderedRanges = setOf("kotlin.ranges.until", "kotlin.Int.rangeTo", "kotlin.Int.rangeUntil",
    "kotlin.Char.rangeTo", "kotlin.Char.rangeUntil", "kotlin.Long.rangeTo", "kotlin.Long.rangeUntil")
private val indexRanges = setOf("kotlin.collections.<get-indices>", "kotlin.text.<get-indices>")
private val ranges = setOf("kotlin.Int.rangeTo", "kotlin.Int.rangeUntil", "kotlin.ranges.until", "kotlin.ranges.downTo")
private fun Slot.use(): Read = Read(also { read = true })

private fun Body.temporary(hint: String, type: KType, at: SourceSpan, mutable: Boolean = false) =
    Slot(unique("kzc_$hint", names), type, mutable, at)

private fun Body.addTo(list: Expression, value: Expression, node: IrExpression) =
    SequenceCall(SequenceOp.ADD, source.at(node), listOf(list, value), Scalar.BOOL)

private fun Body.lambdaParameters(
    action: IrSimpleFunction, arguments: List<Expression>, mutable: Boolean = false,
): List<Let> {
    if (action.parameters.size != arguments.size) source.fail(action, "unsupported lambda signature")
    return action.parameters.mapIndexed { index, param ->
        val arg = arguments[index]
        val slot = temporary(param.name.asString().trim('<', '>'), arg.type, source.at(param), mutable)
        slot.readOnly = arg.restricted()
        slots[param.symbol] = slot
        Let(slot, arg)
    }
}

private fun Body.scopeFunction(node: IrCall, name: String): Expression {
    val forwarded = inlineCalls.forwarded(node.arguments.lastOrNull())
    if (forwarded != null && name in setOf("let", "run", "with")) {
        return forwarded(node.arguments.dropLast(1).map { expression(it ?: source.fail(node, "missing receiver")) })
    }
    val action = node.arguments.lastOrNull().lambdaFunction()
        ?: source.fail(node, "$name requires an inline lambda")
    val args = node.arguments.dropLast(1).map { expression(it ?: source.fail(node, "missing argument")) }
    val bindings = lambdaParameters(action, args, mutable = name == "apply")
    val result = inlineBody(action, false)
    return if (name == "also" || name == "apply") {
        Block(bindings + Evaluate(result), bindings.single().slot.use())
    } else Block(bindings, result)
}

/** A loop always captures the receiver and its endpoints once. Lists use get
 * even when a particular instance currently has a contiguous buffer. */
private data class Iteration(
    val prefix: List<Statement>,
    val index: Slot,
    val first: Expression,
    val last: Expression,
    val inclusive: Boolean,
    val down: Boolean,
    val item: Expression,
    val receiver: Expression? = null,
) {
    fun loop(body: List<Statement>) = IntRangeLoop(index, first, last, inclusive, down, body)
}

private fun Body.iteration(receiver: IrExpression): Iteration {
    val at = source.at(receiver)
    val index = temporary("i", Scalar.INT, at)
    val call = receiver as? IrCall
    val name = call?.symbol?.owner?.fqNameWhenAvailable?.asString()
    if (call != null && name in ranges) {
        val bounds = call.arguments.map { expression(it ?: source.fail(receiver, "unsupported range")) }
        if (bounds.size != 2 || bounds.any { it.type != Scalar.INT }) source.fail(receiver, "expected Int range")
        val start = temporary("start", Scalar.INT, at)
        val end = temporary("end", Scalar.INT, at)
        val down = name == "kotlin.ranges.downTo"
        return Iteration(listOf(Let(start, bounds[0]), Let(end, bounds[1])), index, start.use(), end.use(),
            down || name == "kotlin.Int.rangeTo", down, index.use())
    }
    val reverse = name == "kotlin.ranges.reversed"
    val inner = if (reverse) call.arguments.firstOrNull() as? IrCall else call
    val indices = inner?.symbol?.owner?.fqNameWhenAvailable?.asString() in indexRanges
    val sourceValue = if (indices) inner!!.arguments.first()!! else receiver
    val input = expression(sourceValue)
    val seq = temporary("source", input.type, at)
    seq.readOnly = input.restricted()
    val ref = seq.use()
    val size: Expression
    val item: Expression
    when (val type = input.type) {
        TextType -> {
            size = TextCall(TextOp.LENGTH, listOf(ref), Scalar.INT, at)
            item = if (indices) index.use() else TextCall(TextOp.GET, listOf(ref, index.use()), Scalar.CHAR, at)
        }
        is SequenceType -> {
            if (type.projectsElements) allocates = true
            size = SequenceCall(SequenceOp.SIZE, at, listOf(ref), Scalar.INT)
            item = if (indices) index.use() else SequenceCall(SequenceOp.GET, at, listOf(ref, index.use()), type.element)
        }
        else -> source.fail(receiver, "expected a supported iterable type")
    }
    if (!indices) mayFail = true
    if (indices && reverse) {
        val last = Binary(Operator.SUBTRACT, size, IntegerLiteral(1), Scalar.INT)
        return Iteration(listOf(Let(seq, input)), index, last, IntegerLiteral(0), true, true, item, ref)
    }
    return Iteration(listOf(Let(seq, input)), index, IntegerLiteral(0), size, false, false, item, ref)
}

internal fun Body.sequenceLoop(block: IrContainerExpression): List<Statement>? {
    // The JVM frontend inserts a platform-null check around ArrayList's
    // iterator. Our built-in arrays and lists always supply an iterator.
    val init = (block.statements.firstOrNull() as? IrVariable)?.initializer ?: return null
    val iterator = if (init is IrTypeOperatorCall && init.operator == IrTypeOperator.IMPLICIT_NOTNULL)
        init.argument as? IrCall ?: return null else init as? IrCall ?: return null
    if (iterator.symbol.owner.name.asString() != "iterator") return null
    val receiver = iterator.arguments.firstOrNull() ?: return null
    if ((receiver as? IrCall)?.symbol?.owner?.fqNameWhenAvailable?.asString() in ranges) return null
    val loop = block.statements.getOrNull(1) as? IrWhileLoop ?: return null
    val body = loop.body as? IrContainerExpression ?: return null
    val variable = body.statements.firstOrNull() as? IrVariable ?: return null
    val iteration = iteration(receiver)
    val binding = bind(variable)
    binding.readOnly = iteration.item.restricted()
    loops.addLast(loop)
    val statements = body.statements.drop(1).flatMap(::statement)
    loops.removeLast()
    return iteration.prefix + iteration.loop(listOf(Let(binding, iteration.item)) + statements)
}

private fun Body.pipeline(node: IrCall, operation: String): Expression {
    val receiver = node.arguments.firstOrNull() ?: source.fail(node, "missing receiver")
    val plan = iteration(receiver)
    val at = source.at(node)
    val resultType = types.resolve(node.type, source, node)
    val action = node.arguments.lastOrNull().lambdaFunction()
    val forwarded = inlineCalls.forwarded(node.arguments.lastOrNull())
    val hasAction = action != null || forwarded != null
    if (operation in setOf("first", "last", "isNotEmpty", "isEmpty")) {
        val collection = plan.receiver
        if (collection?.type !is SequenceType || node.arguments.size != 1) source.fail(node, "unsupported $operation overload")
        val value = when (operation) {
            "isEmpty" -> Binary(Operator.EQ, plan.last, IntegerLiteral(0), Scalar.BOOL)
            "isNotEmpty" -> Binary(Operator.GT, plan.last, IntegerLiteral(0), Scalar.BOOL)
            else -> {
                val index = if (operation == "first") IntegerLiteral(0)
                    else Binary(Operator.SUBTRACT, plan.last, IntegerLiteral(1), Scalar.INT)
                SequenceCall(SequenceOp.GET, at, listOf(collection, index), resultType, ThrowableTypes.noSuchElement)
            }
        }
        return Block(plan.prefix, value)
    }
    if (!hasAction && node.arguments.size == 1 && plan.receiver != null && operation in setOf("count", "any", "none")) {
        val value = when (operation) {
            "count" -> plan.last
            "any" -> Binary(Operator.GT, plan.last, IntegerLiteral(0), Scalar.BOOL)
            else -> Binary(Operator.EQ, plan.last, IntegerLiteral(0), Scalar.BOOL)
        }
        return Block(plan.prefix, value)
    }
    val body = mutableListOf<Statement>()
    val output = temporary("result", resultType, at, true)
    val result = output.use()
    val element = temporary("item", plan.item.type, at)
    element.readOnly = plan.item.restricted()
    body += Let(element, plan.item)
    val params = if (!hasAction) emptyList() else when (operation) {
        "fold" -> listOf(result, element.use())
        "mapIndexed", "forEachIndexed" -> listOf(plan.index.use(), element.use())
        else -> listOf(element.use())
    }
    if (!hasAction && !(operation in setOf("sum", "any", "none", "count") && node.arguments.size == 1)) {
        source.fail(node, "$operation requires an inline lambda")
    }
    if (action != null) body += lambdaParameters(action, params)
    val transformed = forwarded?.invoke(params) ?: action?.let { inlineBody(it, false) }
        ?: if (operation == "sum") element.use() else UnitValue
    val prefix = plan.prefix.toMutableList()
    fun initial(value: Expression, assigned: Boolean = true) {
        output.written = assigned
        prefix += Let(output, value)
    }
    fun update(value: Expression) = Assign(output, value, at)
    val one = IntegerLiteral(1)
    when (operation) {
        "forEach", "forEachIndexed" -> {
            body += Evaluate(transformed)
            return Block(prefix + plan.loop(body), UnitValue)
        }
        in materializedPipelines -> {
            val sequence = resultType as? SequenceType ?: source.fail(node, "expected a list result")
            allocates = true
            initial(NewSequence(sequence, IntegerLiteral(0), at), assigned = false)
            val map = operation.startsWith("map")
            val value = if (map) transformed else element.use()
            val append = Evaluate(addTo(result, stored(value, sequence.element, node), node))
            if (map) body += append
            else {
                val test = if (operation == "filter") transformed else Unary(UnaryOp.NOT, transformed, Scalar.BOOL)
                body += Branch(listOf(test to listOf(append)))
            }
        }
        "fold" -> {
            val start = expression(node.arguments.getOrNull(1) ?: source.fail(node, "expected initial value"))
            initial(stored(start, resultType, node))
            body += update(stored(transformed, resultType, node))
        }
        "sum", "sumOf", "count" -> {
            if (resultType !in setOf(Scalar.INT, Scalar.LONG, Scalar.FLOAT, Scalar.DOUBLE)) {
                source.fail(node, "unsupported aggregate result $resultType")
            }
            val zero = IntegerLiteral(0)
            initial(if (resultType == Scalar.INT) zero else Convert(zero, resultType))
            val item = if (operation == "count") one else transformed
            val operand = if (item.type == resultType) item else Convert(item, resultType)
            val increment = update(Binary(Operator.ADD, result, operand, resultType))
            if (operation == "count" && hasAction) body += Branch(listOf(transformed to listOf(increment)))
            else body += increment
        }
        "any", "none", "all" -> {
            initial(BooleanLiteral(operation != "any"))
            val condition = when {
                !hasAction -> BooleanLiteral(true)
                operation == "all" -> Unary(UnaryOp.NOT, transformed, Scalar.BOOL)
                else -> transformed
            }
            val done = listOf(update(BooleanLiteral(operation == "any")), Jump.BREAK)
            body += Branch(listOf(condition to done))
        }
        else -> source.fail(node, "unsupported collection operation $operation")
    }
    return Block(prefix + plan.loop(body), result)
}

/** The JVM FIR2IR phase emits IrFunctionExpression. The KLIB reader can
 * present the very same inline lambda as an unbound rich reference. */
internal fun IrExpression?.lambdaFunction(): IrSimpleFunction? = when (this) {
    is IrFunctionExpression -> function
    is IrRichFunctionReference -> invokeFunction.takeIf {
        boundValues.isEmpty() && invokeFunction.body != null &&
            (origin == IrStatementOrigin.LAMBDA || reflectionTargetSymbol is org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol)
    }
    else -> null
}
