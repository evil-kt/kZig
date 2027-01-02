@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.util.isNullable
import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function

internal class Body(
    internal var source: SourceInput,
    private val fn: IrFunction,
    internal val original: LogicalFunction,
    internal val signatures: Map<IrSimpleFunction, LogicalFunction>,
    private val modules: ModuleGraph,
    globals: Set<String>,
    internal val types: Types,
    private val instantiate: (IrSimpleFunction, List<KType>, IrCall, SourceInput) -> LogicalFunction?,
    private val helpers: MutableList<Function>,
    private val workerOuter: Map<IrValueSymbol, Slot>? = null,
    private val dependencies: DependencyBinding? = null,
    private val slices: List<ScalarSlice> = emptyList(),
    private val liftedSeed: Pair<IrCall, Slot>? = null,
    private val nativeCallback: Boolean = false,
    private val lexicalParent: Body? = null,
) {
    private val captures = linkedMapOf<Slot, Slot>()
    private val closures = mutableMapOf<IrValueSymbol, Projected>()
    internal val calls = mutableSetOf<String>()
    internal val inlineCalls = InlineCalls(this)
    private var manualConstruction: IrConstructorCall? = null
    internal val tasks = linkedMapOf<IrValueSymbol, TaskPlan>()
    internal var inTask = false
    internal val expandingDefaults = mutableSetOf<IrValueParameter>()
    internal val expandingConstructors = mutableSetOf<IrConstructor>()
    internal val construction = mutableMapOf<IrValueSymbol, MutableMap<String, Slot>>()
    internal var allocates = false
    internal var mayFail = false
    internal val slots = mutableMapOf<IrValueSymbol, Slot>()
    internal val names = globals.toMutableSet()
    internal val loops = ArrayDeque<IrLoop>()

    fun lower(erasedTarget: LogicalFunction? = null): Function {
        val parameters = original.parameters.mapIndexed { i, slot ->
            val receiver = fn.parameters[i].kind == IrParameterKind.DispatchReceiver
            Slot(unique(slot.name, names), slot.type, receiver, slot.source).also {
                it.receiver = receiver
                it.readOnly = slot.readOnly
                it.cBuffer = slot.cBuffer
                slots[fn.parameters[i].symbol] = it
            }
        }
        val body = if (erasedTarget != null || fn is IrConstructor) {
            val prefix = mutableListOf<Statement>()
            val inputs = parameters.toMutableList()
            val arity = erasedTarget?.parameters?.size ?: fn.parameters.size
            for (param in fn.parameters.take(arity).drop(parameters.size)) {
                val default = param.defaultValue?.expression ?: source.fail(param, "missing default value")
                val type = types.resolve(param.type, source, param)
                val slot = Slot(unique(param.name.asString(), names), type, source = source.at(param))
                prefix += Let(slot, adapt(expression(default), type))
                slots[param.symbol] = slot
                inputs += slot
            }
            val args = inputs.map { Read(it.also { slot -> slot.read = true }) }
            val value = if (erasedTarget == null) {
                val record = original.result as RecordType
                allocates = allocates || record.identity
                construct(record, fn as IrConstructor, args, fn)
            } else {
                // Use ordinary Kotlin adaptations for boxing, checked recovery
                // and GC rooting. An erased receiver may still be writable.
                val values = args.zip(erasedTarget.parameters) { arg, actual ->
                    if (arg.slot.receiver && (arg.type as? RecordType)?.identity == false) arg.slot.written = true
                    adapt(arg, actual.type)
                }
                calls += erasedTarget.symbol
                adapt(Call(erasedTarget.symbol, values, erasedTarget.result, original.location), original.result)
            }
            prefix + Return(value, original.location)
        } else if (fn is IrSimpleFunction && fn.correspondingPropertySymbol?.owner in types.packageFields && !fn.customAccessor()) {
            val property = requireNotNull(fn.correspondingPropertySymbol).owner
            val slot = types.packageFields.getValue(property)
            if (fn == property.getter) listOf(Return(Read(slot.also { it.read = true }), original.location))
            else listOf(Assign(slot.also { it.written = true }, Read(parameters.single().also { it.read = true }), original.location))
        } else if (original.linkage.imported) emptyList() else {
            val block = fn.body as? IrBlockBody ?: source.fail(fn, "missing function body")
            if (slices.isEmpty()) block.statements.flatMap(::statement) else withSlices(block.statements)
        }
        return PhysicalFunction(original.symbol, original.linkage, if (nativeCallback) parameters else parameters + captures.values, original.result,
            original.location, body, calls, entry = original.entry, sourceName = original.sourceName,
            zigImport = original.zigImport, captures = if (nativeCallback) captures.values.toList() else emptyList(),
            noEscape = original.noEscape, isolated = original.isolated, constraints = original.constraints,
            instance = original.instance, genericArguments = original.arguments,
            allocates = allocates || (original.entry && parameters.isNotEmpty()),
            member = parameters.firstOrNull()?.receiver == true, tasks = tasks.values.toList(),
            mayFail = mayFail || (original.linkage == Linkage.EXPORT && parameters.any { it.type is RefType }))
    }

    private fun withSlices(items: List<IrStatement>): List<Statement> = buildList {
        var next = 0
        for (slice in slices) {
            while (next < slice.first) addAll(statement(items[next++]))
            val helper = slice.helper ?: scalarHelper(slice, items)?.also {
                helpers += it
                slice.helper = it
            }
            if (helper == null) {
                while (next <= slice.last) addAll(statement(items[next++]))
                continue
            }
            val argument = slice.seed?.let(::expression) ?: Read(slots.getValue(slice.input!!).also { it.read = true })
            val call = Call(helper.symbol, listOf(argument), helper.result, slice.region.source)
            calls += helper.symbol
            val out = slice.output
            when {
                out == null -> add(Return(call, slice.region.source))
                slice.inPlace -> add(Assign(slots.getValue(out).also { it.written = true }, call, slice.region.source))
                else -> add(Let(bind(out.owner as IrVariable), call))
            }
            next = slice.last + 1
        }
        while (next < items.size) addAll(statement(items[next++]))
    }

    /** The helper owns its slots. A mutable live-in is copied into a local;
     * the sole observable write is committed by the caller on normal return. */
    private fun scalarHelper(slice: ScalarSlice, items: List<IrStatement>): Function? {
        val at = slice.region.source
        val inputType = slice.seed?.type ?: slice.input!!.owner.type
        val input = types.resolve(inputType, source, fn) as? Scalar ?: return null
        val result = types.resolve(slice.output?.owner?.type ?: fn.returnType, source, fn) as? Scalar ?: return null
        if (input.bytes == 0 || result.bytes == 0) return null
        val arg = Slot("kzt_seed", input, source = at).also { it.read = true }
        val label = "${original.sourceName}.<scalar${slice.region.id}>"
        val signature = LogicalFunction(slice.symbol, Linkage.INTERNAL, listOf(arg), result, at, sourceName = label)
        val inner = Body(source, fn, signature, signatures, modules, names, types, instantiate, helpers,
            liftedSeed = slice.seed?.let { it to arg })
        val code = mutableListOf<Statement>()
        if (slice.input != null) {
            if (slice.mutatesInput) {
                val state = Slot("kzt_state", input, mutable = true, source = at)
                inner.slots[slice.input] = state
                code += Let(state, Read(arg))
            } else inner.slots[slice.input] = arg
        }
        for (i in slice.first..slice.last) code += inner.statement(items[i])
        if (slice.output != null) {
            val slot = inner.slots.getValue(slice.output)
            slot.read = true
            code += Return(Read(slot), at)
        }
        if (inner.allocates || inner.mayFail || inner.calls.isNotEmpty() || inner.tasks.isNotEmpty()) return null
        val info = ExtractedRegion(slice.template, slice.region.id, slice.symbol, slice.region.kind, input, result, at)
        return PhysicalFunction(slice.symbol, Linkage.INTERNAL, listOf(arg), result, at, code,
            sourceName = label, extracted = info)
    }

    internal fun bind(v: IrVariable): Slot =
        Slot(unique(v.name.asString(), names), types.resolve(v.type, source, v), v.isVar, source.at(v)).also { slots[v.symbol] = it }

    internal fun statement(node: IrStatement): List<Statement> = when (node) {
        is IrVariable if node.type.isScopeToken() -> { inlineCalls.bindScope(node); emptyList() }
        is IrVariable if node.isTask() -> {
            if (workerOuter != null) source.fail(node, "suspended tasks inside a worker are not supported")
            listOf(startTask(node))
        }
        is IrVariable -> {
            val slot = bind(node)
            val initial = node.initializer?.let { adapt(expression(it), slot.type) }
            if (initial != null) dependencies?.observe(node, initial)
            val type = slot.type
            if (type is ZigNative && type.kind == NativeKind.TYPE && slot.mutable)
                source.fail(node, "Zig type tokens require an immutable binding")
            if (node.origin == IrDeclarationOrigin.IR_TEMPORARY_VARIABLE && node.name.asString() == "<receiver>" &&
                type is RecordType && !type.identity && initial != null
            ) slot.alias = initial
            if (initial?.restricted() == true && slot.type !is Scalar) slot.readOnly = true
            if (slot.type is RefType && !slot.mutable) slot.refSource = initial
            if (!slot.mutable && initial is Projected && initial.op == ZigOp.CALLBACK && initial.args.isNotEmpty()) {
                // A val aliases the closure recipe, never an unbound function pointer.
                closures[node.symbol] = initial
                emptyList()
            } else listOf(Let(slot, initial))
        }
        is IrSetField if node.symbol.owner.correspondingPropertySymbol?.owner in types.packageFields -> {
            val slot = types.packageFields.getValue(node.symbol.owner.correspondingPropertySymbol!!.owner)
            slot.written = true
            listOf(Assign(slot, stored(expression(node.value), slot.type, node), source.at(node)))
        }
        is IrSetField -> {
            val slot = initializing(node.receiver, node.symbol.owner.name.asString())
            if (slot != null) {
                slot.written = true
                listOf(Assign(slot, stored(expression(node.value), slot.type, node), source.at(node)))
            } else {
                val target = backingField(node)
                writeLocation(target.receiver, node)
                listOf(SetField(target.field, target.receiver, stored(expression(node.value), target.field.type, node), source.at(node)))
            }
        }
        is IrCall if node.symbol.owner.correspondingPropertySymbol?.owner?.setter === node.symbol.owner &&
            !node.symbol.owner.customAccessor() && node.symbol.owner.correspondingPropertySymbol?.owner?.parent !is IrFile ->
            listOf(projectedCall(node, node.symbol.owner.fqNameWhenAvailable?.asString())?.let(::Evaluate) ?: setField(node))
        is IrSetValue -> {
            if (!nativeCallback && workerOuter?.containsKey(node.symbol) == true)
                source.fail(node, "cannot assign to a captured worker variable")
            val slot = slots[node.symbol] ?: capture(node.symbol, node)
            if (slot in captures.values && slot.type !is Scalar && slot.type !is ZigNative)
                source.fail(node, "cannot replace a captured managed reference across a native callback")
            slot.written = true
            val value = adapt(expression(node.value), slot.type)
            dependencies?.observe(node, value)
            if (value.restricted() && slot.type !is Scalar) slot.readOnly = true
            listOf(Assign(slot, value, source.at(node)))
        }
        is IrReturn if fn is IrConstructor || node.returnTargetSymbol != fn.symbol -> listOf(Evaluate(inlineCalls.localReturn(node)))
        is IrReturn -> {
            val value = adapt(expression(node.value), original.result)
            dependencies?.observe(node, value)
            if (value.restricted() && original.result !is Scalar && (original.result as? RefType)?.readOnly != true) {
                source.fail(node, "read-only view cannot be returned as mutable")
            }
            listOf(Return(value, source.at(node)))
        }
        is IrContainerExpression -> {
            if (node.origin == IrStatementOrigin.FOR_LOOP) sequenceLoop(node) ?: listOf(rangeLoop(node))
            else node.statements.flatMap(::statement)
        }
        is IrWhen -> listOf(Branch(node.branches.map { expression(it.condition) to statement(it.result) }))
        is IrLoop -> {
            loops.addLast(node)
            val body = node.body?.let(::statement).orEmpty()
            loops.removeLast()
            listOf(Loop(expression(node.condition), body, node is IrDoWhileLoop))
        }
        is IrBreakContinue -> {
            if (node.loop != loops.lastOrNull()) source.fail(node, "unsupported jump to outer loop")
            listOf(if (node is IrBreak) Jump.BREAK else Jump.CONTINUE)
        }
        is IrTypeOperatorCall if node.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT -> statement(node.argument)
        // A discarded local read has no side effects. In particular, K2 leaves a
        // trailing GET_VAR of the old value when ++/-- is coerced to Unit.
        is IrGetValue, is IrConst -> emptyList()
        is IrExpression -> listOf(Evaluate(expression(node)))
        else -> source.fail(node, "unsupported statement ${node.javaClass.simpleName}")
    }

    /** Recognize the K2 IntProgression pattern before any JVM-specific loop lowering. */
    private fun rangeLoop(block: IrContainerExpression): IntRangeLoop {
        fun unsupported(): Nothing = source.fail(block, "expected integer range in for loop")
        val iterator = (block.statements.firstOrNull() as? IrVariable)?.initializer as? IrCall ?: unsupported()
        val range = iterator.arguments.firstOrNull() as? IrCall ?: unsupported()
        val symbol = range.symbol.owner.fqNameWhenAvailable?.asString()
        if (symbol !in setOf("kotlin.Int.rangeTo", "kotlin.Int.rangeUntil", "kotlin.ranges.until", "kotlin.ranges.downTo")) {
            unsupported()
        }
        val loop = block.statements.getOrNull(1) as? IrWhileLoop ?: unsupported()
        val body = loop.body as? IrContainerExpression ?: unsupported()
        val variable = body.statements.firstOrNull() as? IrVariable ?: unsupported()
        val args = range.arguments.map { expression(it ?: unsupported()) }
        if (args.size != 2 || args.any { it.type != Scalar.INT } || !variable.type.isInt()) unsupported()
        val slot = bind(variable)
        loops.addLast(loop)
        val statements = body.statements.drop(1).flatMap(::statement)
        loops.removeLast()
        val down = symbol == "kotlin.ranges.downTo"
        return IntRangeLoop(slot, args[0], args[1], down || symbol == "kotlin.Int.rangeTo", down, statements)
    }

    internal fun expression(node: IrExpression): Expression = when (node) {
        is IrGetEnumValue -> {
            val klass = node.type.classOrNull?.owner
            if (klass == null || types.nativeDeclaration(klass) == null) enumValue(node)
            else Projected(ZigOp.ENUM, emptyList(), types.resolve(node.type, source, node), source.at(node), node.symbol.owner.name.asString())
        }
        is IrGetField if node.symbol.owner.correspondingPropertySymbol?.owner in types.packageFields ->
            Read(types.packageFields.getValue(node.symbol.owner.correspondingPropertySymbol!!.owner).also { it.read = true })
        is IrGetField -> {
            val slot = initializing(node.receiver, node.symbol.owner.name.asString())
            if (slot == null) backingField(node) else Read(slot.also { it.read = true })
        }
        is IrGetValue if node.type.isScopeToken() -> source.fail(node, "cannot store or return an allocation scope")
        is IrGetValue if node.symbol in tasks -> source.fail(node, "a task must stay in its defining frame")
        is IrGetValue if node.symbol in construction -> source.fail(node, "cannot expose this during construction")
        is IrGetValue if node.symbol in closures -> closures.getValue(node.symbol).copy(location = source.at(node))
        is IrGetValue -> {
            val slot = slots[node.symbol] ?: capture(node.symbol, node)
            Read(slot.also { it.read = true })
        }
        is IrConst if node.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() in unsignedNames -> {
            val type = types.resolve(node.type, source, node) as Scalar
            val bits = (node.value as Number).toLong().toULong()
            Literal(bits and (ULong.MAX_VALUE shr (64 - type.bytes * 8)), type)
        }
        is IrConst -> when (val value = node.value) {
            is Int -> IntegerLiteral(value)
            is Boolean -> BooleanLiteral(value)
            null -> NullRef.also { types.usesRefs = true }
            is String -> Literal(value, TextType.also { types.usesText = true })
            is Number, is Char -> Literal(value, types.resolve(node.type, source, node))
            else -> source.fail(node, "unsupported literal ${node.kind}")
        }
        is IrVararg -> materializeVararg(node)
        is IrStringConcatenation -> {
            types.usesText = true
            allocates = true
            node.arguments.map { asText(expression(it), it) }.reduce { a, b ->
                TextCall(TextOp.CONCAT, listOf(a, b), TextType, source.at(node))
            }
        }
        is IrGetObjectValue if node.type.isUnit() -> UnitValue
        is IrGetObjectValue if node.symbol.owner.fqNameWhenAvailable?.asString() in scalarCompanions -> UnitValue
        is IrConstructorCall -> {
            types.checkDeclaration(node.symbol.owner, source.at(node), "constructor")
            val resolved = types.resolve(node.type, source, node)
            val constructed = if (resolved is ZigNative) {
                if (resolved.declaration?.nativeKind != ZigNominal.STRUCT) source.fail(node, "invalid Zig constructor")
                arguments(node) { args -> Projected(ZigOp.STRUCT, args, resolved, source.at(node)) }
            } else if (resolved.unsigned) {
                val data = node.arguments.singleOrNull() ?: source.fail(node, "unsigned constructor requires one value")
                Convert(expression(data), resolved)
            } else if (resolved is ExceptionType && node in types.diagnostics) {
                mayFail = true
                sdkException(resolved, node)
            } else if (resolved is ExceptionType) {
                mayFail = true
                exception(resolved, node)
            } else if (resolved is SequenceType) {
                allocates = true
                newSequence(node, resolved)
            } else {
                val type = resolved as? RecordType ?: source.fail(node, "unsupported constructor")
                arguments(node) { args ->
                    allocates = allocates || (type.identity && node !== manualConstruction)
                    construct(type, node.symbol.owner, args, node)
                }
            }
            dependencies?.observe(node, constructed)
            constructed
        }
        is IrThrow -> {
            mayFail = true
            Raise(expression(node.value), source.at(node))
        }
        is IrTry -> {
            mayFail = true
            val type = types.resolve(node.type, source, node)
            val start = adapt(expression(node.tryResult), type)
            dependencies?.observe(node, start)
            val handlers = node.catches.map {
                val slot = bind(it.catchParameter)
                val target = slot.type as? ExceptionType ?: source.fail(it, "unsupported catch type")
                val result = adapt(expression(it.result), type)
                dependencies?.observe(it, result)
                Catch(slot, target, result)
            }
            Try(start, handlers, node.finallyExpression?.let(::statement).orEmpty(), type)
        }
        is IrCall -> if (liftedSeed?.first === node) Read(liftedSeed.second)
            else call(node).also { dependencies?.observe(node, it) }
        is IrWhen -> {
            val type = types.resolve(node.type, source, node)
            val arms = mutableListOf<Pair<Expression, Expression>>()
            for (branch in node.branches) {
                val condition = expression(branch.condition)
                val fallback = branch.result as? IrCall
                val value = if (condition == BooleanLiteral(true) && fallback?.symbol?.owner?.fqNameWhenAvailable?.asString() ==
                    "kotlin.internal.throwNoWhenBranchMatchedException" && exhaustsZigErrors(arms)) {
                    Projected(ZigOp.UNREACHABLE, emptyList(), Scalar.NEVER, source.at(node))
                } else adapt(expression(branch.result), type)
                dependencies?.observe(branch, value)
                arms += condition to value
            }
            Choice(arms, type)
        }
        is IrContainerExpression if node.origin == IrStatementOrigin.FOR_LOOP -> Block(statement(node), UnitValue)
        is IrContainerExpression -> {
            val last = node.statements.lastOrNull() as? IrExpression
            if (last == null || node.type.isUnit()) {
                Block(node.statements.flatMap(::statement), UnitValue)
            } else Block(node.statements.dropLast(1).flatMap(::statement), expression(last))
        }
        is IrReturn if fn is IrConstructor || node.returnTargetSymbol != fn.symbol -> inlineCalls.localReturn(node)
        is IrReturn, is IrBreakContinue -> Exit(statement(node).single())
        is IrTypeOperatorCall if node.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT ->
            Block(statement(node.argument), UnitValue)
        is IrTypeOperatorCall -> typeOperator(node).also { dependencies?.observe(node, it) }
        else -> source.fail(node, "unsupported expression ${node.javaClass.simpleName}")
    }

    internal fun stored(value: Expression, target: KType, node: org.jetbrains.kotlin.ir.IrElement): Expression {
        if (value.restricted() && target !is Scalar && target != TextType && (target as? RefType)?.readOnly != true) {
            val borrowed = value.rootSlot()
            val owner = borrowed?.completion
            if (owner != null) {
                throw CompilationError(Diagnostic(
                    Stage.IR, "arena reference escapes through complete callback via '${borrowed.name}', copy the referenced data first",
                    source.at(node), related = listOfNotNull(owner, borrowed.source).distinct(),
                ))
            }
            throw CompilationError(Diagnostic(
                Stage.IR, "cannot store a read-only view as a writable reference, keep ReadOnlyRef or copy the value",
                source.at(node), related = listOfNotNull(borrowed?.source),
            ))
        }
        return adapt(value, target)
    }

    internal fun adapt(value: Expression, target: KType): Expression {
        val from = value.type
        if (from == target || from == Scalar.NEVER) return value
        if (target is ZigNative) {
            if (target.nullable && value === NullRef) return Projected(ZigOp.NULL, emptyList(), target, source.at(fn))
            if (from is ZigNative && from.copy(nullable = target.nullable) == target)
                return Projected(if (target.nullable) ZigOp.CONST else ZigOp.UNWRAP, listOf(value), target, source.at(fn))
            if (target.kind == NativeKind.ERROR && (from as? ZigNative)?.declaration?.nativeKind == ZigNominal.ERROR)
                return Projected(ZigOp.CONST, listOf(value), target, source.at(fn))
            source.fail(fn, "incompatible Zig projection ${from.name} to ${target.name}")
        }
        if (from is ZigNative) source.fail(fn, "cannot erase or implicitly convert a native Zig value")
        if (value === NullRef && target is DynamicType) return EmptyBox(target)
        if (from is OptionalType && target is DynamicType) {
            if (value.restricted()) source.fail(fn, "cannot erase a read-only view")
            val binding = Slot(unique("kzc_optional", names), from, source = original.location).also { it.read = true }
            val input = Read(binding)
            val converted = adapt(RequirePresent(input, checked = false), target)
            return Block(listOf(Let(binding, value)), Choice(listOf(
                Equal(input, MakeOptional(from), false) to EmptyBox(target),
                BooleanLiteral(true) to converted,
            ), target))
        }
        if (from is DynamicType && target is OptionalType) return unbox(value, target, CastMode.NULLABLE)
        if (target is ExceptionType) {
            val actual = ((from as? OptionalType)?.payload ?: from) as? ExceptionType
            if (actual != null) {
                val input = if (from is OptionalType) RequirePresent(value, checked = false) else value
                // Explicit casts have already emitted their checks in typeOperator.
                if (actual.extends(target)) return input
                if (target.extends(actual)) return ExceptionView(input, target)
            }
        }
        if (target is OptionalType) {
            if (value === NullRef) return MakeOptional(target)
            if (from is OptionalType) {
                val parent = target.payload
                val child = from.payload
                if (parent is ExceptionType && child is ExceptionType && child.extends(parent)) return value
                source.fail(fn, "incompatible nullable types $from and $target")
            }
            return MakeOptional(target, adapt(value, target.payload))
        }
        if (from is OptionalType) {
            // K2 supplies an implicit smart cast for safe calls, and the raw
            // temporary in the non-null arm of an Elvis expression.
            if (from.payload == target) return RequirePresent(value, checked = false)
            source.fail(fn, "cannot erase nullable $from, test for null first")
        }
        if (value === NullRef) return value
        if (from is RefType && target is RefType && from.value != target.value) {
            source.fail(fn, "Ref conversion changes the target layout, read the value explicitly")
        }
        if (from is SequenceType && target is SequenceType && from.element != target.element) {
            if (target.projectsElements && from.element is DynamicType) return value
            if (!target.projectsElements || from.element is RefType || value.restricted()) {
                source.fail(fn, "sequence conversion requires an incompatible element layout, use an explicit map")
            }
            allocates = true
            val payload = (from.element as? OptionalType)?.payload ?: from.element
            types.remember(payload)
            if (!payload.byReference) types.boxSites++
            return ListView(value, target, source.at(fn))
        }
        if (target is DynamicType) {
            if (from is RefType || value.restricted()) source.fail(fn, "cannot erase a reference or read-only view")
            if (from is DynamicType) return value
            types.remember(from)
            if (!from.byReference) {
                allocates = true
                types.boxSites++
            }
            return Pack(value, target)
        }
        if (from is DynamicType) {
            if (target is RecordType && target.identity) {
                // A class recovered from erased storage is already a handle.
                // Defer the decision about a runtime check until all uses are known.
                types.remember(target)
                return Unpack(value, target, CastMode.NULLABLE, implicitReference = true)
            }
            return unbox(value, target, CastMode.REQUIRED)
        }
        return value
    }

    private fun unbox(value: Expression, type: KType, mode: CastMode, sourceNullable: Boolean = true): Expression {
        val target = (type as? OptionalType)?.payload ?: type
        if (target is RefType || target == Scalar.UNIT || target == Scalar.NEVER) {
            source.fail(fn, "cannot obtain ${target.name} from type erasure")
        }
        if (mode != CastMode.SAFE) mayFail = true
        types.remember(target)
        return Unpack(value, type, mode, sourceNullable)
    }

    private fun typeOperator(node: IrTypeOperatorCall): Expression {
        val arg = expression(node.argument)
        val sequence = arg.type as? SequenceType
        val targetName = node.typeOperand.classOrNull?.owner?.fqNameWhenAvailable?.asString()
        val listView = targetName in setOf("kotlin.collections.Iterable", "kotlin.collections.Collection", "kotlin.collections.List")
        if (sequence != null && listView && node.operator in setOf(IrTypeOperator.INSTANCEOF, IrTypeOperator.NOT_INSTANCEOF)) {
            // All supported Iterable values here are list-backed. Arrays
            // have a separate protocol even though both support iteration.
            val matches = sequence.kind != SequenceKind.ARRAY
            return Block(listOf(Evaluate(arg)), BooleanLiteral(matches == (node.operator == IrTypeOperator.INSTANCEOF)))
        }
        val target = if (sequence != null && listView &&
            (node.typeOperand as? IrSimpleType)?.arguments?.singleOrNull() is IrStarProjection
        ) SequenceType(sequence.element, SequenceKind.LIST) else types.resolve(node.typeOperand, source, node)
        val sourceFailure = ((arg.type as? OptionalType)?.payload ?: arg.type) as? ExceptionType
        val targetFailure = ((target as? OptionalType)?.payload ?: target) as? ExceptionType
        if (sourceFailure != null && targetFailure != null) {
            when (node.operator) {
                IrTypeOperator.SAFE_CAST -> return Unpack(arg, OptionalType(targetFailure), CastMode.SAFE)
                IrTypeOperator.CAST -> {
                    val nullable = target is OptionalType
                    if (!sourceFailure.extends(targetFailure) || arg.type is OptionalType && !nullable) {
                        mayFail = true
                        return Unpack(arg, target, if (nullable) CastMode.NULLABLE else CastMode.REQUIRED,
                            sourceNullable = arg.type is OptionalType)
                    }
                }
                else -> Unit
            }
        }
        if (target is RefType && arg.type is RefType && !(arg.type as RefType).canViewAs(target)) {
            source.fail(node, "cannot obtain ${target.kind.fq} authority from ${(arg.type as RefType).kind.fq}")
        }
        if (target is RefType && !target.readOnly && (arg.restricted() || arg.type !is RefType)) {
            source.fail(node, "cannot convert a read-only or erased view into a writable Ref")
        }
        return when (node.operator) {
            IrTypeOperator.INSTANCEOF, IrTypeOperator.NOT_INSTANCEOF -> {
                val actual = (target as? OptionalType)?.payload ?: target
                if (arg.type == TextType && actual == TextType) {
                    return Block(listOf(Evaluate(arg)), BooleanLiteral(node.operator == IrTypeOperator.INSTANCEOF))
                }
                types.remember(actual)
                val test = TypeTest(arg, actual, node.typeOperand.isNullable())
                if (node.operator == IrTypeOperator.INSTANCEOF) test else Unary(UnaryOp.NOT, test, Scalar.BOOL)
            }
            IrTypeOperator.SAFE_CAST -> {
                if (target is RefType || arg.type is RefType && arg !== NullRef) {
                    source.fail(node, "cannot recover a Ref through a safe cast")
                }
                val result = types.resolve(node.type, source, node)
                val actual = (target as? OptionalType)?.payload ?: target
                val concrete = (arg.type as? OptionalType)?.payload ?: arg.type
                when {
                    arg.type is DynamicType -> unbox(arg, result, CastMode.SAFE)
                    arg === NullRef -> adapt(NullRef, result)
                    concrete == actual || actual == ANY || concrete is RecordType && actual in concrete.interfaces ->
                        adapt(arg, result)
                    else -> Block(listOf(Evaluate(arg)), adapt(NullRef, result))
                }
            }
            IrTypeOperator.CAST, IrTypeOperator.IMPLICIT_CAST, IrTypeOperator.IMPLICIT_NOTNULL -> {
                if (node.operator == IrTypeOperator.CAST && arg.type is DynamicType) {
                    val mode = if (node.typeOperand.isNullable()) CastMode.NULLABLE else CastMode.REQUIRED
                    unbox(arg, target, mode, sourceNullable = node.argument.type.isNullable())
                } else if (node.operator == IrTypeOperator.CAST && (arg.type as? OptionalType)?.payload == target) {
                    mayFail = true
                    RequirePresent(arg)
                } else if (target is DynamicType && target != ANY && arg.type is DynamicType && arg.type != target) {
                    mayFail = true
                    Unpack(arg, target)
                } else adapt(arg, target)
            }
            else -> source.fail(node, "unsupported type operator ${node.operator}")
        }
    }

    /** A value field may be assigned only through an actual mutable location. */
    private fun writeLocation(receiver: Expression, node: IrExpression) {
        if (receiver.restricted()) source.fail(node, "cannot write through a read-only view")
        if ((receiver.type as? RecordType)?.identity == true) return
        when (receiver) {
            is Read -> {
                val slot = receiver.slot
                val alias = slot.alias
                if (alias != null) return writeLocation(alias, node)
                if (!slot.mutable) source.fail(node, "cannot mutate value in val '${slot.name}', use a var location")
                slot.written = true
            }
            is Deref -> Unit
            is SequenceCall -> if (!receiver.stable()) source.fail(node, "cannot mutate an unstable list element")
            is GetField -> {
                if (!receiver.field.mutable) source.fail(node, "cannot write through val field '${receiver.field.name}'")
                writeLocation(receiver.receiver, node)
            }
            else -> source.fail(node, "cannot mutate a temporary value")
        }
    }

    private fun backingField(node: IrFieldAccessExpression): GetField {
        val field = node.symbol.owner
        val property = (fn as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
        if (property?.backingField != field) source.fail(node, "unsupported direct backing-field access")
        val receiver = expression(node.receiver ?: source.fail(node, "missing property receiver"))
        val storage = (receiver.type as? RecordType)?.fields?.find { it.name == property.name.asString() }
            ?: source.fail(node, "missing field ${property.name}")
        return GetField(storage, receiver)
    }

    private fun setField(node: IrCall): Statement {
        val key = node.symbol.owner.name.asString().removePrefix("<set-").removeSuffix(">")
        initializing(node.arguments.firstOrNull(), key)?.let { slot ->
            slot.written = true
            val value = expression(node.arguments[1] ?: source.fail(node, "missing property value"))
            return Assign(slot, stored(value, slot.type, node), source.at(node))
        }
        val base = expression(node.arguments[0] ?: source.fail(node, "missing receiver"))
        val ref = base.type as? RefType
        val receiver = if (ref == null) base else Deref(base, ref.value)
        if (ref?.kind == RefKind.GLOBAL) mayFail = true
        if (ref != null && node.symbol.owner.name.asString() == "<set-value>") {
            if (ref.kind == RefKind.SELF_HOST && (ref.value as? RecordType)?.identity == true) {
                source.fail(node, "cannot replace the identity of a manually owned object")
            }
            if (ref.kind == RefKind.GLOBAL) source.fail(node, "replace a global root by registering a new handle")
            if (base.restricted()) source.fail(node, "cannot write through a read-only Ref")
            val value = expression(node.arguments[1] ?: source.fail(node, "missing value"))
            return SetRef(base, stored(value, ref.value, node), source.at(node))
        }
        val field = types.field(node.symbol.owner) ?: (receiver.type as? RecordType)?.fields?.find {
            it.name == node.symbol.owner.name.asString().removePrefix("<set-").removeSuffix(">")
        } ?: source.fail(node, "unsupported property setter")
        types.checkField(field, source.at(node), writing = true)
        if (!field.mutable) source.fail(node, "cannot assign to val '${field.name}'")
        writeLocation(receiver, node)
        val value = expression(node.arguments[1] ?: source.fail(node, "missing value"))
        if (value.restricted() && field.type !is Scalar && (field.type as? RefType)?.readOnly != true) {
            source.fail(node, "cannot store a read-only view in a mutable field")
        }
        dependencies?.observe(node, GetField(field, receiver))
        return SetField(field, receiver, adapt(value, field.type), source.at(node))
    }

    internal fun asText(value: Expression, node: IrExpression, path: Set<KType> = emptySet()): Expression {
        types.usesText = true
        val type = value.type
        if (type == TextType) return value
        if (type is ExceptionType) return exceptionText(value, source.at(node))
        if (type is RecordType && type.enumeration) return enumText(type, value, source.at(node))
        if (type is OptionalType) {
            val slot = Slot(unique("kzc_nullable", names), type, source = source.at(node)).also { it.read = true }
            val local = Read(slot)
            val result = Choice(listOf(
                Equal(local, MakeOptional(type), false) to Literal("null", TextType),
                BooleanLiteral(true) to asText(RequirePresent(local, checked = false), node, path),
            ), TextType)
            return Block(listOf(Let(slot, value)), result)
        }
        if (value == NullRef || value is EmptyBox) return Literal("null", TextType)
        allocates = true
        if (type is DynamicType) return TextCall(TextOp.DYNAMIC, listOf(value), TextType, source.at(node))
        if (type is Scalar && type != Scalar.UNIT && type != Scalar.NEVER) {
            return TextCall(TextOp.SCALAR, listOf(value), TextType, source.at(node))
        }
        if (type !is RecordType || !type.data) source.fail(node, "no string conversion for ${type.name}")
        if (type in path) source.fail(node, "recursive data toString needs an explicit implementation")
        val slot = Slot(unique("kzc_text", names), type, source = source.at(node)).also { it.read = true }
        val self = Read(slot)
        val simple = type.qualifiedName.substringBefore('<').substringAfterLast('.')
        val parts = mutableListOf<Expression>(Literal("$simple(", TextType))
        type.dataFields.forEachIndexed { i, field ->
            val prefix = if (i == 0) "" else ", "
            parts += Literal("$prefix${field.name}=", TextType)
            parts += asText(GetField(field, self), node, path + type)
        }
        parts += Literal(")", TextType)
        val output = parts.reduce { a, b -> TextCall(TextOp.CONCAT, listOf(a, b), TextType, source.at(node)) }
        val result = if (!type.identity) output else Choice(listOf(
            Equal(self, NullRef, true) to Literal("null", TextType), BooleanLiteral(true) to output,
        ), TextType)
        return Block(listOf(Let(slot, value)), result)
    }

    private fun text(node: IrCall, fq: String?): Expression? {
        if (fq == "kotlin.<get-code>") {
            return Convert(expression(node.arguments.single() ?: source.fail(node, "missing char")), Scalar.INT)
        }
        val op = when (fq) {
            "kotlin.String.<get-length>", "kotlin.CharSequence.<get-length>" -> TextOp.LENGTH
            "kotlin.String.get", "kotlin.CharSequence.get" -> TextOp.GET
            "kotlin.String.compareTo" -> TextOp.COMPARE
            "kotlin.String.isEmpty", "kotlin.text.isEmpty", "kotlin.text.isNotEmpty" -> TextOp.EMPTY
            "kotlin.text.isBlank", "kotlin.text.isNotBlank" -> TextOp.BLANK
            "kotlin.text.trim" -> TextOp.TRIM
            "kotlin.text.toByte", "kotlin.text.toShort", "kotlin.text.toInt", "kotlin.text.toLong",
            "kotlin.text.toByteOrNull", "kotlin.text.toShortOrNull", "kotlin.text.toIntOrNull",
            "kotlin.text.toLongOrNull" -> TextOp.PARSE
            "kotlin.String.plus" -> TextOp.CONCAT
            "kotlin.text.substring", "kotlin.String.subSequence", "kotlin.CharSequence.subSequence" -> TextOp.PART
            "kotlin.text.toCharArray" -> TextOp.CHARS
            "kotlin.text.concatToString" -> TextOp.FROM_CHARS
            "kzig.readUtf8" -> TextOp.READ_UTF8
            "kzig.writeUtf8" -> TextOp.WRITE_UTF8
            else -> return null
        }
        types.usesText = true
        val args = node.arguments.map { expression(it ?: source.fail(node, "unsupported overload of $fq")) }.toMutableList()
        if (op == TextOp.CONCAT) args[1] = asText(args[1], node)
        if (op == TextOp.PART && args.size !in 2..3 ||
            op in setOf(TextOp.FROM_CHARS, TextOp.CHARS) && args.size != 1) {
            source.fail(node, "unsupported overload of $fq")
        }
        if (op in setOf(TextOp.EMPTY, TextOp.BLANK, TextOp.TRIM) &&
            (args.size != 1 || args[0].type != TextType)) source.fail(node, "unsupported overload of $fq")
        val result = types.resolve(node.type, source, node)
        if (op == TextOp.PARSE) {
            if (args.size !in 1..2 || args[0].type != TextType || args.size == 2 && args[1].type != Scalar.INT) {
                source.fail(node, "unsupported integer parser $fq")
            }
            if (result !is OptionalType || args.size > 1) mayFail = true
        }
        if (op == TextOp.GET) mayFail = true
        if (op.allocates) allocates = true
        val text = TextCall(op, args, result, source.at(node))
        return if (fq == "kotlin.text.isNotEmpty" || fq == "kotlin.text.isNotBlank") Unary(UnaryOp.NOT, text, Scalar.BOOL)
        else text
    }

    private fun scopes(node: IrCall, fq: String?): Expression? {
        if (fq in manualNames) {
            val op = manualNames.getValue(fq!!)
            val raw = node.arguments.last() ?: source.fail(node, "missing memory argument")
            val type = types.resolve(node.type, source, node)
            val subject = (type as? RefType)?.value as? RecordType
            val argument = if (op == ManualOp.ALLOC && subject?.identity == true) {
                if (raw !is IrConstructorCall) source.fail(raw, "manual identity allocation needs a fresh constructor expression")
                val previous = manualConstruction
                manualConstruction = raw
                val lowered = try { expression(raw) } finally { manualConstruction = previous }
                var result = lowered
                while (result is Block) result = result.value
                if (result !is Construct || result.type != subject) source.fail(raw, "expected a direct object initializer")
                result.manual = true
                lowered
            } else expression(raw)
            types.usesManual = true
            types.usesRefs = true
            if (op == ManualOp.ATTACH) allocates = true
            if (op != ManualOp.FREE) mayFail = true
            return Manual(op, argument, type, source.at(node))
        }
        val complete = fq == "kzig.complete"
        if (!complete && fq != "kzig.arena" && fq != "kzig.invoke") return null
        types.usesRegions = true
        val receiver = if (complete) node.arguments.firstOrNull() else node
        // Reordered named arguments can wrap the immediate arena call in
        // compiler temporaries. Evaluate only this synthetic prefix before
        // entering the region. User-stored ArenaComplete values stay illegal.
        val reordered = (receiver as? IrContainerExpression)?.takeIf {
            it.origin == IrStatementOrigin.ARGUMENTS_REORDERING_FOR_CALL
        }
        val arena = (reordered?.statements?.lastOrNull() ?: receiver) as? IrCall
            ?: source.fail(node, "complete must immediately follow arena")
        if (complete && arena.symbol.owner.fqNameWhenAvailable?.asString() != "kzig.arena") {
            source.fail(node, "complete must immediately follow arena")
        }
        val prefix = reordered?.statements?.dropLast(1)?.flatMap(::statement).orEmpty()
        val copying = fq != "kzig.invoke" && arena.arguments.size == 5
        val capacity: Int
        val kind = if (fq == "kzig.invoke") {
            capacity = 0
            val destination = inlineCalls.scope(arena.arguments.first() ?: source.fail(node, "missing memory target"))
            if (destination == RegionKind.GLOBAL) allocates = true
            destination
        } else {
            val strict = arena.arguments[0]?.let {
                (it as? IrConst)?.value as? Boolean ?: source.fail(it, "strict must be a compile-time boolean")
            } ?: copying
            capacity = arena.arguments[1]?.let {
                (it as? IrConst)?.value as? Int ?: source.fail(it, "capacity must be a compile-time integer")
            } ?: 65536
            if (capacity !in 0..1048576) source.fail(arena, "arena capacity must be between 0 and 1048576 bytes")
            if (strict) RegionKind.STRICT else RegionKind.ARENA
        }
        val buffer = if (fq == "kzig.invoke") null else arena.arguments[2]?.let {
            if (kind != RegionKind.STRICT || arena.arguments[1] == null) {
                source.fail(it, "an external buffer needs strict = true and an explicit byte capacity")
            }
            mayFail = true
            types.usesManual = true
            expression(it)
        }
        val action = arena.arguments.lastOrNull().lambdaFunction()
            ?: source.fail(arena, "scope requires an immediate lambda")
        val snapshot = if (!copying) null else {
            val sourceValue = arena.arguments[3] ?: source.fail(arena, "missing snapshot input")
            val param = action.parameters.singleOrNull() ?: source.fail(action, "snapshot requires an input binding")
            val type = types.resolve(param.type, source, param)
            val binding = Slot(unique(param.name.asString(), names), type, source = source.at(param))
            slots[param.symbol] = binding
            mayFail = true
            Snapshot(adapt(expression(sourceValue), type), binding)
        }
        val body = inlineBody(action, complete)
        val type = types.resolve(node.type, source, node)
        if (!complete) return Region(kind, body, capacity, buffer, null, null, source.at(arena), type, snapshot)
        val callback = node.arguments.last().lambdaFunction()
            ?: source.fail(node, "complete requires an immediate callback")
        val param = callback.parameters.single()
        val slot = Slot(unique(param.name.asString(), names), body.type, source = source.at(param))
        slot.readOnly = true
        slot.completion = source.at(arena)
        slots[param.symbol] = slot
        val result = inlineBody(callback, false)
        val region = Region(kind, body, capacity, buffer, slot, result, source.at(arena), type, snapshot)
        return if (prefix.isEmpty()) region else Block(prefix, region)
    }

    internal fun inlineBody(action: IrSimpleFunction, consume: Boolean): Expression {
        val items = (action.body as? IrBlockBody)?.statements ?: source.fail(action, "missing region body")
        val last = (items.lastOrNull() as? IrReturn)?.takeIf { it.returnTargetSymbol == action.symbol }
        // A Nothing-returning lambda can end in a direct THROW, non-local
        // return or call. K2 emits no synthetic RETURN for these bodies.
        val terminal = if (last == null && action.returnType.isNothing()) items.lastOrNull() as? IrExpression else null
        val statements = (if (last == null && terminal == null) items else items.dropLast(1)).flatMap(::statement)
        val value = if (consume) {
            val wrapper = last?.value as? IrConstructorCall
            if (wrapper?.type?.classOrNull?.owner?.fqNameWhenAvailable?.asString() != "kzig.ArenaComplete") {
                source.fail(action, "arena must return ArenaComplete(value) directly")
            }
            expression(wrapper.arguments.single() ?: source.fail(wrapper, "missing completion value"))
        } else (last?.value ?: terminal)?.let(::expression) ?: UnitValue
        return if (statements.isEmpty()) value else Block(statements, value)
    }

    private fun reference(node: IrCall, qualified: String?): Expression? {
        val name = node.symbol.owner.name.asString()
        if (qualified == "kzig.Ref") {
            val value = expression(node.arguments.first() ?: source.fail(node, "borrow needs storage"))
            if (!value.stable()) source.fail(node, "Ref requires stable storage, use a variable or a fixed array element")
            val slot = value.rootSlot()
            slot?.addressTaken = true
            if (slot?.mutable == true) slot.written = true
            val kind = if (value.writable()) RefKind.REF else RefKind.READ_ONLY
            types.usesRefs = true
            val direct = slot != null && value.type.alwaysAligned()
            if (!direct && value !is Deref) allocates = true
            return Address(value, RefType(value.type, kind), source.at(node), direct)
        }
        val owner = node.symbol.owner
        val synthetic = owner.origin is IrDeclarationOrigin.GeneratedByPlugin ||
            owner.correspondingPropertySymbol?.owner?.origin is IrDeclarationOrigin.GeneratedByPlugin
        if (!synthetic && qualified?.startsWith("kzig.") != true) return null
        val arg = node.arguments.firstOrNull() ?: return null
        val raw = arg.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()
        if (RefKind.entries.none { it.fq == raw }) return null
        val ref = expression(arg)
        val type = ref.type as? RefType ?: source.fail(node, "unresolved Ref target")
        val target = Deref(ref, type.value)
        if (type.kind == RefKind.GLOBAL) mayFail = true
        if (name == "readOnly") return ReadOnly(ref, RefType(type.value, RefKind.READ_ONLY))
        if (name == "<get-value>") return target
        if (name == "access") {
            val lambda = node.arguments.getOrNull(1).lambdaFunction()
                ?: source.fail(node, "access requires an immediate lambda")
            val param = lambda.parameters.single()
            val slot = Slot(unique(param.name.asString(), names), type.value)
            slot.alias = target
            slots[param.symbol] = slot
            val body = (lambda.body as? IrBlockBody)?.statements ?: source.fail(node, "missing access body")
            val ret = body.lastOrNull() as? IrReturn
            val statements = (if (ret == null) body else body.dropLast(1)).flatMap(::statement)
            val result = ret?.let { expression(it.value) } ?: UnitValue
            if (result.type is RefType) source.fail(node, "access cannot return a borrowed Ref")
            return Block(listOf(Let(slot, target)) + statements, result)
        }
        if (name.startsWith("<get-")) {
            val field = (type.value as? RecordType)?.fields?.find {
                it.name == name.removePrefix("<get-").removeSuffix(">")
            } ?: source.fail(node, "unknown Ref field $name")
            types.checkField(field, source.at(node))
            return GetField(field, target)
        }
        val receiverType = type.value as? RecordType ?: return null
        val rest = node.arguments.drop(1).map { expression(it ?: source.fail(node, "missing argument")) }
        val method = signatures.entries.singleOrNull { (fn, info) ->
            fn.name.asString() == name && types.declarations[fn.parent] == receiverType &&
                info.parameters.drop(1).map { it.type } == rest.map { it.type }
        } ?: source.fail(node, "unknown method $name through Ref")
        modules.check(source.at(node), method.value.location, method.key, name)
        calls.add(method.value.symbol)
        return Call(method.value.symbol, listOf(target) + rest, method.value.result, source.at(node))
    }

    internal fun nativeLambda(lambda: IrSimpleFunction, signature: ZigNative, site: SourceSpan): Projected {
        val params = lambda.parameters.map { p ->
            Slot(unique(p.name.asString(), names), types.resolve(p.type, source, p), source = source.at(p))
        }
        val type = types.resolve(lambda.returnType, source, lambda)
        if (params.map { it.type } + type != signature.arguments)
            source.fail(lambda, "incompatible Zig callback type")
        val symbol = unique("kz_callback_${helpers.size}", names)
        val logical = LogicalFunction(symbol, Linkage.INTERNAL, params, type, site)
        val child = Body(source, lambda, logical, signatures, modules, names, types, instantiate, helpers,
            workerOuter = slots.filterKeys { it !in closures }, nativeCallback = true,
            lexicalParent = this.takeIf { it.nativeCallback })
        val persistent = signature.kind == NativeKind.CLOSURE
        val callback = child.lower().copy(cLambda = signature.cFunction, persistentCallback = persistent)
        if (persistent) {
            if (inTask) source.fail(lambda, "cannot create a persistent callback in a suspended task")
            allocates = true
            mayFail = true
        }
        if (signature.cFunction && params.size > 8) source.fail(lambda, "C callback lambdas support up to eight parameters")
        for ((outer, local) in child.captures) {
            if (persistent && outer.mutable && outer.type is Scalar) {
                if (outer in captures.values && !outer.closureCell)
                    source.fail(lambda, "cannot persist a borrowed callback variable")
                outer.closureCell = true
                local.closureCell = true
            }
            if (local.written) outer.written = true
            if (local.addressTaken) source.fail(lambda, "cannot take the address of a callback capture")
        }
        helpers += callback
        calls.add(symbol)
        return Projected(if (persistent) ZigOp.CLOSURE else ZigOp.CALLBACK,
            child.captures.keys.map(::Read), signature, site, symbol)
    }

    private fun capture(symbol: IrValueSymbol, node: IrExpression): Slot {
        val input = workerOuter?.get(symbol) ?: lexicalParent?.capture(symbol, node)
            ?: source.fail(node, "unknown variable ${symbol.owner.name}")
        if (nativeCallback) {
            if (input.alias != null || input.type is RefType || (input.type as? ZigNative)?.kind == NativeKind.TYPE)
                source.fail(node, "cannot capture borrowed or compile-time storage '${input.name}'")
        } else if (input.mutable || input.alias != null || input.addressTaken) {
            source.fail(node, "worker requires an immutable, independent value for ${input.name}")
        }
        input.read = true
        return captures.getOrPut(input) {
            Slot(unique("kzc_capture_${input.name}", names), input.type, nativeCallback && input.mutable, source.at(node)).also {
                it.readOnly = input.readOnly
            }
        }
    }

    private fun parallel(node: IrCall): Expression {
        if (workerOuter != null || inTask) source.fail(node, "workers cannot be nested in a worker or suspended task")
        val count = expression(node.arguments.first() ?: source.fail(node, "missing worker count"))
        val action = node.arguments.last().lambdaFunction() ?: source.fail(node, "parallelInt requires an immediate lambda")
        if (action.parameters.size != 1) source.fail(node, "parallelInt expects an Int index")
        val signature = LogicalFunction(
            "kzt_worker_${helpers.size}", Linkage.INTERNAL, listOf(Slot("index", Scalar.INT)),
            Scalar.INT, source.at(action), sourceName = "${original.sourceName}.<worker>",
        )
        val child = Body(source, action, signature, signatures, modules, names, types, instantiate, helpers, slots.toMap())
        val worker = child.lower().copy(allocates = true, mayFail = true, worker = true)
        helpers += worker
        calls += worker.symbol
        allocates = true
        mayFail = true
        return ParallelInt(count, worker.symbol, child.captures.keys.map(::Read), source.at(node))
    }

    private fun call(node: IrCall): Expression {
        val target = node.symbol.owner
        val qualified = target.fqNameWhenAvailable?.asString()
        if (modules.sdk == Sdk.NONE && target.parent is IrPackageFragment &&
            qualified?.startsWith("kotlin.") == true && !qualified.startsWith("kotlin.internal.ir.") &&
            qualified !in languageOperations) {
            source.fail(node, "--sdk=none does not provide $qualified")
        }
        val table = target.correspondingPropertySymbol?.owner?.backingField
        if (table != null && types.sourceOf(target)?.module == STDLIB_MODULE) {
            // The SDK loader has verified that this is a private literal table.
            val constructor = table.initializer?.expression as? IrCall ?: source.fail(node, "invalid Core lookup table")
            val data = constructor.arguments.singleOrNull() as? IrVararg ?: source.fail(node, "invalid Core table initializer")
            types.resolve(node.type, source, node)
            return IntTable(data.elements.map { (it as IrConst).value as Int })
        }
        val zig = modules.zigTargets[target]
        if (zig == null) projectedCall(node, qualified)?.let { return it }
        if (zig is MachineOp) return arguments(node) { args ->
            MachineCall(zig, args, types.resolve(node.type, source, node) as Scalar)
        }

        if (qualified in scalarComparisons || qualified == "kotlin.Comparable.compareTo") {
            val values = node.arguments.map { expression(it ?: source.fail(node, "missing operand")) }
            if (values.size != 2) source.fail(node, "compareTo requires two operands")
            val (left, right) = values
            if (qualified == "kotlin.Comparable.compareTo" && left.type == right.type) {
                if (left.type == TextType) return TextCall(TextOp.COMPARE, values, Scalar.INT, source.at(node))
                if (left.type is RecordType) {
                    val method = signatures.entries.singleOrNull { (declaration, signature) ->
                        signature.parameters.size == 2 && signature.parameters.all { it.type == left.type } &&
                            declaration.overriddenSymbols.any {
                                it.owner.fqNameWhenAvailable?.asString() == "kotlin.Comparable.compareTo"
                            }
                    }?.value ?: source.fail(node, "missing Comparable implementation for ${left.type}")
                    calls += method.symbol
                    return Call(method.symbol, values, Scalar.INT, source.at(node))
                }
            }
            val a = left.type as? Scalar ?: source.fail(node, "expected a numeric receiver")
            val b = right.type as? Scalar ?: source.fail(node, "expected a numeric argument")
            val common = when {
                a == b -> a
                a.unsigned && b.unsigned -> if (a.bytes > b.bytes) a else b
                a.unsigned || b.unsigned -> source.fail(node, "cannot mix signed and unsigned compareTo operands")
                a == Scalar.DOUBLE || b == Scalar.DOUBLE -> Scalar.DOUBLE
                a == Scalar.FLOAT || b == Scalar.FLOAT -> Scalar.FLOAT
                a == Scalar.LONG || b == Scalar.LONG -> Scalar.LONG
                else -> Scalar.INT
            }
            val inputs = values.map { if (it.type == common) it else Convert(it, common) }
            return MachineCall(MachineOp.Compare, inputs, Scalar.INT)
        }
        inlineCalls.lower(node)?.let { return it }
        openEnumCall(node)?.let { return it }
        enumCall(node, qualified)?.let { return it }
        val member = target.name.asString()
        if ((member == "<get-message>" || member == "<get-cause>" || member == "toString" && node.arguments.size == 1) &&
            target.parent is IrClass && types.isThrowable(target.parent as IrClass)) {
            val arg = node.arguments.firstOrNull() ?: source.fail(node, "missing exception receiver")
            val value = expression(arg)
            val receiver = if (value.type is OptionalType) RequirePresent(value, checked = false) else value
            if (receiver.type !is ExceptionType) source.fail(node, "unsupported exception receiver")
            return when (member) {
                "<get-cause>" -> ExceptionCause(receiver)
                "<get-message>" -> exceptionMessage(receiver, source.at(node))
                else -> exceptionText(receiver, source.at(node))
            }
        }
        if (qualified == "kotlin.error") {
            val message = node.arguments.singleOrNull() ?: source.fail(node, "error expects one message")
            mayFail = true
            return Raise(NewException(ThrowableTypes.state, asText(expression(message), message)), source.at(node))
        }
        if (qualified == "kzig.parallelInt") return parallel(node)
        if (qualified == "kotlin.synchronized") {
            val lock = expression(node.arguments.first() ?: source.fail(node, "missing lock object"))
            if ((lock.type as? RecordType)?.identity != true) source.fail(node, "synchronized requires a concrete identity class")
            if (lock.restricted()) source.fail(node, "cannot lock a read-only view")
            val action = node.arguments.last().lambdaFunction() ?: source.fail(node, "synchronized requires an immediate lambda")
            val result = types.resolve(node.type, source, node)
            return Synchronized(lock, adapt(inlineBody(action, false), result), source.at(node), result)
        }
        if (qualified?.startsWith("kotlin.concurrent.atomics.") == true) return atomic(node)
        if (qualified?.startsWith("kzig.experimental.") == true) return taskCall(node, qualified)
        if (qualified in setOf("kotlin.io.readln", "kotlin.io.readlnOrNull", "kotlin.io.readLine")) {
            types.usesText = true
            allocates = true
            return ReadLine(qualified != "kotlin.io.readln", source.at(node))
        }
        if (qualified == "kotlin.io.println" || qualified == "kotlin.io.print") {
            types.usesText = true
            mayFail = true
            val arg = node.arguments.singleOrNull()
            val text = if (arg == null) Literal("", TextType) else asText(expression(arg), arg)
            return Print(text, qualified.endsWith("println"), source.at(node))
        }
        if (qualified == "kzig.monotonicNanos") return MonotonicNanos(source.at(node))
        if (qualified?.startsWith("kzig.GlobalGC.") == true || qualified?.startsWith("kzig.GlobalMemory.") == true) {
            val op = SharedOp.entries.firstOrNull { it.name.replace("_", "") == target.name.asString().uppercase() }
                ?: source.fail(node, "unknown shared operation $qualified")
            val arg = node.arguments.getOrNull(1)?.let(::expression)
            val type = types.resolve(node.type, source, node)
            val subject = when (op) {
                SharedOp.WEAK -> arg?.type as? RecordType
                SharedOp.OPEN_WEAK -> type as? RecordType
                else -> (type as? RefType)?.value as? RecordType
            }
            if (op in setOf(SharedOp.ROOT, SharedOp.OPEN, SharedOp.WEAK, SharedOp.OPEN_WEAK)) {
                if (subject?.identity != true) source.fail(node, "global roots require an identity class")
            }
            allocates = true
            mayFail = true
            types.usesRefs = true
            return Shared(op, arg, type, subject, source.at(node))
        }
        if (qualified?.startsWith("kzig.LocalGC.") == true) {
            allocates = true
            return LocalGc(GcOp.valueOf(target.name.asString().uppercase()), source.at(node))
        }
        if (qualified == "kotlin.toString") {
            val raw = node.arguments.firstOrNull() ?: source.fail(node, "missing string receiver")
            return asText(expression(raw), raw)
        }
        if (qualified == "kotlin.hashCode") return Hash(expression(node.arguments.first() ?: source.fail(node, "missing hash input")))
        if (qualified == "kotlin.internal.ir.CHECK_NOT_NULL") {
            val value = expression(node.arguments.first() ?: source.fail(node, "expected a reference"))
            if ((value.type as? ZigNative)?.nullable == true) {
                mayFail = true
                return Projected(ZigOp.UNWRAP, listOf(value), (value.type as ZigNative).copy(nullable = false), source.at(node), "checked")
            }
            if (value.type !is RefType && value.type !is OptionalType && value.type !is DynamicType && (value.type as? RecordType)?.identity != true) source.fail(node, "unsupported !! target")
            mayFail = true
            return RequirePresent(value)
        }
        text(node, qualified)?.let { return it }
        scopes(node, qualified)?.let { return it }
        reference(node, qualified)?.let { return it }
        sequence(node, qualified)?.let { return it }
        val templated = target.typeParameters.isNotEmpty() || (target.parent as? IrClass)?.typeParameters?.isNotEmpty() == true
        val resolved = signatures[target] ?: if (templated && target.fileOrNull != null) {
            val supplied = node.typeArguments.map { types.resolve(it ?: source.fail(node, "expected a concrete type"), source, node) }
            instantiate(target, supplied, node, source)
        } else null
        // Only sites rewritten by the SDK linker may call a bridge to an
        // internal unsigned function. Visibility of all other calls is intact.
        val bridge = resolved?.location?.module == STDLIB_MODULE && node in modules.sdkBridges
        if (resolved != null && !bridge) modules.check(source.at(node), resolved.location, target, target.name.asString())
        if (qualified?.startsWith("java.") == true || qualified?.startsWith("kotlin.jvm.") == true) {
            source.fail(node, "JVM API '$qualified' has no kZig implementation")
        }
        val field = types.field(target)
        if (field != null) {
            types.checkField(field, source.at(node))
            if (target.correspondingPropertySymbol?.owner?.setter === target) return Block(listOf(setField(node)), UnitValue)
            initializing(node.arguments.firstOrNull(), field.name)?.let { return Read(it.also { slot -> slot.read = true }) }
            return GetField(field, expression(node.arguments.first() ?: source.fail(node, "missing receiver")))
        }
        val parent = target.parent as? IrClass
        val generic = parent?.typeParameters?.isNotEmpty() == true && node.arguments.firstOrNull() != null
        val genericOwner = if (generic) {
            types.resolve(node.arguments.first()!!.type, source, node) as? RecordType
        } else null
        if (genericOwner != null && resolved == null) {
            val property = target.correspondingPropertySymbol?.owner?.name?.asString()
            val index = target.name.asString().removePrefix("component").toIntOrNull()
            val member = if (index != null) genericOwner.fields.getOrNull(index - 1)
                else genericOwner.fields.find { it.name == property }
            if (member != null) {
                types.checkField(member, source.at(node))
                initializing(node.arguments.firstOrNull(), member.name)?.let { return Read(it.also { slot -> slot.read = true }) }
                val value = GetField(member, expression(node.arguments.first()!!))
                return adapt(value, types.resolve(node.type, source, node))
            }
        }
        val owner = genericOwner ?: parent?.let { types.declarations[it] }
        if (owner?.data == true && target.origin == IrDeclarationOrigin.GENERATED_DATA_CLASS_MEMBER) {
            val receiver = expression(node.arguments.first() ?: source.fail(node, "missing data receiver"))
            val member = target.name.asString()
            if (member == "copy") {
                allocates = allocates || owner.identity
                if (owner in types.initialized) return copyWithInitializer(receiver, owner, node)
                return Copy(receiver, node.arguments.drop(1).mapIndexed { i, arg ->
                    arg?.let { stored(expression(it), owner.fields[i].type, node) }
                }, owner)
            }
            val index = member.removePrefix("component").toIntOrNull()
            if (index != null && index in 1..owner.fields.size) return GetField(owner.fields[index - 1], receiver)
        }
        if (resolved != null) return arguments(node, resolved.zigImport?.specialization != null) { args ->
            calls.add(resolved.symbol)
            dependencies?.called(node, resolved.symbol)
            val values = args.mapIndexed { i, arg ->
                val type = resolved.parameters[i].type
                if (arg.restricted() && type is RefType && !resolved.parameters[i].readOnly) {
                    source.fail(node, "cannot pass a read-only view to a mutable Ref parameter")
                }
                if (bridge &&
                    (arg.type == Scalar.UINT && type == Scalar.INT || arg.type == Scalar.ULONG && type == Scalar.LONG)
                ) Convert(arg, type) else adapt(arg, type)
            }
            val native = resolved.zigImport
            if (native != null) {
                checkZigConstants(native, values, node)
                allocates = allocates || native.allocates
                mayFail = mayFail || native.mayFail
            }
            val result = Call(resolved.symbol, values, resolved.result, source.at(node),
                resolved.takeIf { it.instance != null }, native)
            if (target.typeParameters.isNotEmpty() || genericOwner != null)
                adapt(result, types.resolve(node.type, source, node)) else result
        }
        val args = node.arguments.map { expression(it ?: source.fail(node, "unsupported default argument in $qualified")) }
        if (parent != null && (owner != null || qualified?.startsWith("kotlin.") == true)) {
            if (target.name.asString() == "toString" && args.size == 1) return asText(args[0], node)
            if (target.name.asString() == "hashCode" && args.size == 1) return Hash(args[0])
            if (target.name.asString() == "equals" && args.size == 2 && args[0].type == args[1].type) {
                return Equal(args[0], args[1], false)
            }
        }
        if (parent != null && types.interfaceOf(parent) != null) {
            fun overrides(method: IrSimpleFunction): Boolean =
                method.overriddenSymbols.any { it == target.symbol || overrides(it.owner) }
            val candidates = signatures.entries.mapNotNull { (method, signature) ->
                if (!overrides(method)) return@mapNotNull null
                val record = types.declarations[method.parent] ?: return@mapNotNull null
                record to signature.symbol
            }.toMap()
            if (candidates.isEmpty()) source.fail(node, "no concrete target for $qualified")
            val result = types.resolve(node.type, source, node)
            val known = candidates[args.first().type]
            if (known != null) {
                calls.add(known)
                return Call(known, args, result, source.at(node))
            }
            types.virtualCalls++
            candidates.keys.forEach(types::remember)
            calls.addAll(candidates.values)
            return VirtualCall(args, candidates, source.at(node), result)
        }
        if (args.size == 2 && qualified in setOf("kotlin.internal.ir.ieee754equals", "kotlin.internal.ir.IEEE754_EQUALS")) {
            val optional = args.firstNotNullOfOrNull { it.type as? OptionalType }
            if (optional != null) return Equal(adapt(args[0], optional), adapt(args[1], optional), false, ieee = true)
        }
        if (args.size == 2 && qualified in setOf("kotlin.internal.ir.EQEQ", "kotlin.internal.ir.EQEQEQ")) {
            val native = args.firstNotNullOfOrNull { it.type as? ZigNative }
            if (native != null) {
                val comparison = if (args.any { (it.type as? ZigNative)?.nullable == true } || NullRef in args)
                    native.copy(nullable = true) else native
                if (native.kind in setOf(NativeKind.RESULT, NativeKind.ARRAY, NativeKind.SLICE) ||
                    native.declaration?.nativeKind in setOf(ZigNominal.STRUCT, ZigNominal.UNION, ZigNominal.TAGGED_UNION))
                    source.fail(node, "use explicit field comparison for a native aggregate")
                return Equal(adapt(args[0], comparison), adapt(args[1], comparison), false)
            }
            val erased = args.firstNotNullOfOrNull { it.type as? DynamicType }
            if (erased != null) {
                return Equal(adapt(args[0], ANY), adapt(args[1], ANY), qualified == "kotlin.internal.ir.EQEQEQ")
            }
            val type = args.firstNotNullOfOrNull { it.type as? OptionalType }
            if (type != null) {
                if (qualified == "kotlin.internal.ir.EQEQEQ" && NullRef !in args && type.payload !is SequenceType &&
                    type.payload !is ExceptionType && !(source.module == STDLIB_MODULE && type.payload == TextType)) {
                    source.fail(node, "nullable values have no reference identity, use ==")
                }
                return Equal(adapt(args[0], type), adapt(args[1], type), false)
            }
        }
        if (args.size == 2 && NullRef in args && qualified in setOf("kotlin.internal.ir.EQEQ", "kotlin.internal.ir.EQEQEQ")) {
            // Generic specialization can replace T with a non-null payload.
            // Preserve operand evaluation even when null equality is constant.
            val value = args.firstOrNull { it !== NullRef } ?: return BooleanLiteral(true)
            if (value.type is Scalar || value.type == TextType || value.type is ExceptionType ||
                (value.type as? RecordType)?.identity == false || value.type is SequenceType) {
                return Block(listOf(Evaluate(value)), BooleanLiteral(false))
            }
            return Equal(args[0], args[1], true)
        }
        if (args.size == 2 && qualified in setOf("kotlin.internal.ir.EQEQ", "kotlin.internal.ir.EQEQEQ") &&
            (args[0].type is RecordType || args[0].type is DynamicType || args[0].type == TextType ||
                (args[0].type as? SequenceType)?.kind == SequenceKind.ARRAY) && args[0].type == args[1].type
        ) {
            val type = args[0].type
            val identity = qualified == "kotlin.internal.ir.EQEQEQ"
            if (identity && type is RecordType && !type.identity && !type.enumeration) source.fail(node, "value type $type has no reference identity, use ==")
            return Equal(args[0], args[1], identity)
        }
        if (qualified in setOf("kotlin.internal.ir.EQEQ", "kotlin.internal.ir.EQEQEQ") && args.firstOrNull()?.type is ExceptionType) {
            return Equal(args[0], args[1], true)
        }
        val intrinsic = intrinsic(qualified, args) { types.resolve(node.type, source, node) }
            ?: source.fail(node, "unsupported call ${qualified ?: target.name}")
        if (intrinsic is Binary && intrinsic.op in setOf(Operator.DIVIDE, Operator.REMAINDER) &&
            intrinsic.type in setOf(Scalar.INT, Scalar.LONG, Scalar.UINT, Scalar.ULONG)) mayFail = true
        return intrinsic
    }
}

// Primitive operators, built-in array access and counter loops are part
// of the language. Legacy stdlib shims such as sum/let require an SDK when
// the caller explicitly asks for a bare environment.
private val languageOperations = setOf("kotlin.<get-code>", "kotlin.ranges.until", "kotlin.ranges.downTo")
private val scalarComparisons = setOf("kotlin.Float.compareTo", "kotlin.Double.compareTo", "kotlin.Int.compareTo",
    "kotlin.Long.compareTo", "kotlin.Char.compareTo", "kotlin.Short.compareTo", "kotlin.Byte.compareTo",
    "kotlin.Boolean.compareTo") + unsignedNames.keys.map { "$it.compareTo" }

private val manualNames = mapOf(
    "kzig.SelfHostMemory.alloc" to ManualOp.ALLOC, "kzig.SelfHostMemory.attach" to ManualOp.ATTACH,
    "kzig.SelfHostMemory.free" to ManualOp.FREE,
)
