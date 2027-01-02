package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

/** One state per physical implementation, shared by all lowering helpers.
 * Evaluate children in Kotlin order before building parent nodes. */
internal class AstBody(
    val program: Program,
    fn: PhysicalFunction,
    private val taskSlots: Map<Slot, String> = emptyMap(),
    view: ProjectedMethod? = null,
) {
    val projectedReceiver = view?.bind(fn.parameters.first())
    val flow = ControlFlow(this, fn)
    val managed = program.localGc && (fn.symbol in program.allocatorUsers || program.effects[fn.symbol]?.maySuspend == true)
    private val captures = fn.captures.mapIndexed { i, slot ->
        val env = if (fn.persistentCallback) id("kzt_environment") else closure(fn.symbol).call("get")
        val field = env.dot("p$i")
        slot to if (!fn.persistentCallback || slot.closureCell) field.deref() else field
    }.toMap()
    private val delayed = mutableMapOf<Slot, Int>()
    private val uninitialized = mutableMapOf<Slot, String>()
    private val frame = id("kzt_frame")
    private var rootCount = 0
    private var next = 0
    fun temp() = "kzt_${next++}"

    private val rootAllocator = id("kzt_ctx")
    private var context: Z = rootAllocator
    private val used = mutableSetOf<Z>()
    val usesRootAllocator get() = rootAllocator in used
    val allocator: Z get() = context.also { used.add(it) }
    fun uses(ctx: Z) = ctx in used
    fun inScope(ctx: Z, value: Expression, required: Boolean = false): Z {
        val prior = context
        context = ctx
        if (required) used.add(ctx)
        return try { expression(value) } finally { context = prior }
    }

    fun frame(parameters: List<Slot>): List<Z> {
        if (!managed) return emptyList()
        val binds = parameters.mapIndexedNotNull { i, slot ->
            if (!slot.read || !slot.type.tracked()) return@mapIndexedNotNull null
            val binding = if (slot.promoted) "kzt_arg_$i" else name(slot.name)
            frame.call("bind", num(rootCount++), id(binding).addr())
        }
        if (rootCount == 0) return emptyList()
        val gc = id("kzt_GC")
        return listOf(
            ArrayType(num(rootCount), gc.dot("Root")).undefinedVar("kzt_roots"),
            gc.dot("Frame").undefinedVar("kzt_frame"),
            frame.call("enter", id("kzt_current"), id("kzt_roots").addr()),
            defer(frame.call("leave")),
        ) + binds
    }

    fun protectPending(selected: String, value: KType, result: KType): List<Z> {
        if (!managed) return emptyList()
        val root = num(rootCount++)
        val p = temp()
        val arms = buildList {
            fun bind(field: String) = Case(field, "*$p", frame.call("bind", root, id(p)))
            add(bind("failure"))
            if (value.tracked()) add(bind("value"))
            if (result.tracked()) add(bind("returned"))
            add(arm(null, UnitLiteral))
        }
        return listOf(Switch(id(selected), arms, true), defer(frame.call("clear", root)))
    }

    fun protect(binding: String, type: KType? = null): List<Z> {
        if (!managed || type?.tracked() == false) return emptyList()
        val root = num(rootCount++)
        return listOf(frame.call("bind", root, id(binding).addr()), defer(frame.call("clear", root)))
    }

    fun statements(body: List<Statement>): List<Z> = buildList {
        for (s in body) {
            addAll(statement(s))
            if (program.sharedGc && !listOf(s).terminates()) add(invoke("kzt_checkpoint"))
        }
    }

    private fun statement(s: Statement): List<Z> {
        val location = when (s) {
            is Return -> s.location
            is Let -> s.slot.source
            is Assign -> s.location
            is SetField -> s.location
            is SetRef -> s.location
            is StartTask -> s.plan.location
            else -> null
        }
        return flow.site(location) { buildList { lower(s) } }
    }

    private fun MutableList<Z>.lower(s: Statement) {
        when (s) {
            is StartTask -> addAll(startTask(s.plan))
            is Let if s.slot in taskSlots -> s.initializer?.let { add(taskSlot(s.slot).assign(expression(it))) }
            is Assign if s.slot in taskSlots -> add(taskSlot(s.slot).assign(expression(s.value)))
            is Return -> {
                val result = expression(s.value)
                add(if (s.value.type == Scalar.NEVER) terminal(s.value, result) else flow.returns(result))
            }
            is Let -> declare(s)
            is Assign -> {
                val binding = name(s.slot.name)
                val value = expression(s.value)
                val flag = uninitialized[s.slot]
                if (flag == null) add(expression(Read(s.slot)).assign(value)) else {
                    val saved = temp()
                    add(letZ(saved, value))
                    val alloc = flow.allocate(invoke("kzt_new", ty(s.slot.type), allocator, id(saved)))
                    add(ZIf(id(flag).not(), block(id(binding).assign(alloc), id(flag).assign(bool(true))),
                        block(id(binding).deref().assign(id(saved)))))
                }
                delayed[s.slot]?.let { add(frame.call("bind", num(it), id(binding).addr())) }
            }
            is Evaluate -> {
                val x = expression(s.value)
                add(when {
                    s.value is Raise -> x
                    s.value.type == Scalar.UNIT || s.value.type == Scalar.NEVER -> x.group()
                    s.value is Read -> id("_").assign(cast(ty(s.value.type), x))
                    else -> id("_").assign(x)
                })
            }
            is SetRef -> add(writeTo(Deref(s.reference, (s.reference.type as RefType).value), s.value))
            is SetField -> {
                val target = GetField(s.field, s.receiver)
                val loc = requireNotNull(target.fieldLocation(projectedReceiver))
                add(when {
                    loc.physical.projected -> scatter(loc, s.value)
                    pure(s.value) && pure(s.receiver) -> readLocation(loc).assign(expression(s.value))
                    else -> writeTo(target, s.value)
                })
            }
            is Branch -> {
                val arms = s.arms.mapIndexed { i, (test, body) ->
                    val condition = if (i > 0 && test == BooleanLiteral(true)) null else expression(test)
                    condition to ZBlock(statements(body))
                }
                alternatives(arms)?.let(::add)
            }
            is Loop -> {
                val test = expression(s.condition)
                val body = flow.inLoop { statements(s.body) }
                if (s.testAfter) {
                    val first = temp()
                    add(varZ(first, bool(true)))
                    add(While(id(first).op("or", test), null, ZBlock(listOf(id(first).assign(bool(false))) + body)))
                } else add(While(test, null, ZBlock(body)))
            }
            is IntRangeLoop -> {
                val counter = temp()
                val limit = temp()
                add(varZ(counter, expression(s.first), id("i64")))
                add(letZ(limit, expression(s.last), id("i64")))
                val test = id(counter).op(if (s.down) ">=" else if (s.inclusive) "<=" else "<", id(limit))
                val step = id(counter).op(if (s.down) "-=" else "+=", num(1))
                val setup = if (s.slot.read) indexValue(s.slot, id(counter)) else emptyList()
                add(While(test, step, ZBlock(setup + flow.inLoop { statements(s.body) })))
            }
            is Jump -> add(flow.jump(s))
        }
    }

    private fun MutableList<Z>.declare(s: Let) {
        val slot = s.slot
        val initial = s.initializer?.let(::expression) ?: id("undefined")
        val binding = name(slot.name)
        val type = ty(slot.type)
        when {
            slot.closureCell -> {
                add(letZ(binding, flow.allocate(id("kzt_Managed").call("cell", type, initial))))
                addAll(protect(binding))
                return
            }
            slot.promoted && s.initializer == null -> {
                val flag = temp()
                uninitialized[slot] = flag
                add(ZPtr(type).undefinedVar(binding))
                add(varZ(flag, bool(false)))
            }
            slot.stack -> {
                val obj = temp()
                val record = slot.type as RecordType
                add(varZ(obj, fields("data" to initial), invoke("kzt_Payload", id(name(record.name)))))
                add(letZ(binding, id("kzt_Ref").call("direct", id(obj).addr())))
            }
            slot.alias != null && slot.read -> {
                val alias = requireNotNull(slot.alias)
                val location = alias.fieldLocation(projectedReceiver)
                val ptr = if (location?.physical?.projected == true) container(location) { p, _ -> p }
                    else atLocation(alias) { p, _ -> p }
                add(letZ(binding, ptr))
            }
            slot.promoted -> add(letZ(binding, flow.allocate(invoke("kzt_new", type, allocator, initial))))
            !slot.read && !slot.written -> if (s.initializer != null) add(id("_").assign(cast(type, initial)))
            else -> add(Binding(slot.written || s.initializer == null, binding, type, initial))
        }
        if (slot.read && s.initializer != null)
            addAll(protect(binding, if (slot.promoted || slot.alias != null) null else slot.type))
        else if (managed && slot.read && (slot.type.tracked() || slot.promoted) && s.initializer == null) {
            val index = rootCount++
            delayed[slot] = index
            add(defer(frame.call("clear", num(index))))
        }
    }

    fun indexValue(slot: Slot, iterator: Z): List<Z> {
        val value = invoke("@intCast", iterator)
        val binding = name(slot.name)
        if (!slot.promoted) return listOf(letZ(binding, value, id("i32")))
        val allocated = flow.allocate(invoke("kzt_new", id("i32"), allocator, cast("i32", value)))
        return listOf(letZ(binding, allocated)) + protect(binding)
    }

    private fun alternatives(arms: List<Pair<Z?, Z>>): Z? =
        arms.foldRight(null as Z?) { (test, body), rest -> if (test == null) body else Conditional(test, body, rest) }

    private fun taskSlot(slot: Slot) = id("kzt_self").dot(taskSlots.getValue(slot))
    fun expression(e: Expression): Z = when (e) {
        is Projected -> projected(e)
        is Read if e.slot in captures -> captures.getValue(e.slot)
        is Read if e.slot in taskSlots -> taskSlot(e.slot).present()
        is Read -> e.fieldLocation(projectedReceiver)?.let(::readLocation) ?: id(name(e.slot.name)).let {
            if (e.slot.alias != null || e.slot.promoted || e.slot.closureCell || e.slot.receiver && e.slot.written) it.deref() else it
        }
        is IntegerLiteral -> cast("i32", num(e.value))
        is BooleanLiteral -> bool(e.value)
        is Literal -> when (val v = e.value) {
            is ZigEnumTag -> invoke("@backingInt", nativeType(v.owner).dot(name(v.member)))
            is String -> Prefix("comptime", id("kzt_Text").call("from", utf16(v))).group()
            is Float -> cast("f32", invoke("@bitCast", cast("u32", number("0x" + v.toRawBits().toUInt().toString(16)))))
            is Double -> cast("f64", invoke("@bitCast", cast("u64", number("0x" + v.toRawBits().toULong().toString(16)))))
            else -> cast(ty(e.type), number(((v as? Char)?.code ?: v).toString()))
        }
        UnitValue -> UnitLiteral
        is Unary -> Group(Prefix(when (e.op) {
            UnaryOp.NEGATE -> if (e.type.floating) "-" else "-%"
            UnaryOp.NOT -> "!"
            UnaryOp.INV -> "~"
        }, expression(e.value)))
        is Binary -> ordered(listOf(e.left, e.right)) { (a, b) -> binary(e, a, b) }
        is Equal if e.left is MakeOptional && (e.left as MakeOptional).value == null -> expression(e.right).group().dot("has").not().group()
        is Equal if e.right is MakeOptional && (e.right as MakeOptional).value == null -> expression(e.left).group().dot("has").not().group()
        is Equal -> ordered(listOf(e.left, e.right), e.left.type is OptionalType) { (a,b) ->
            equality(e.left.type, a, b, e.byIdentity, e.ieee)
        }
        is Hash -> ordered(listOf(e.value), true) { (v) -> hashCodeOf(e.value.type, v) }
        is Convert -> convert(e)
        is Call -> directCall(e)
        is Choice -> Group(requireNotNull(alternatives(e.arms.mapIndexed { index, (test, value) ->
            val condition = if (index == e.arms.lastIndex && test == BooleanLiteral(true)) null else expression(test)
            condition to expression(value)
        })))
        is org.kzig.ir.Block -> {
            val label = temp()
            val lines = flow.inlineBlock(e.inlineTarget, label) { statements(e.statements) }
            when {
                e.statements.terminates() -> ZBlock(lines, label.takeIf { e.inlineTarget != null })
                e.value.type == Scalar.NEVER -> ZBlock(lines + terminal(e.value, expression(e.value)))
                else -> ZBlock(lines + leave(label, expression(e.value)), label)
            }
        }
        is org.kzig.ir.Exit -> statement(e.statement).single()
        is MonotonicNanos -> invoke("kzt_nanos")
        is ReadOnly -> expression(e.reference)
        is EmptyBox -> id("kzt_Dyn").dot("none")
        NullRef -> id("kzt_Ref").dot("none")
        is MakeOptional -> {
            val t = ty(e.type)
            e.value?.let { t.call("some", expression(it)) } ?: t.dot("none")
        }
        is RequirePresent -> requirePresent(e)
        is GetField -> transfer(e.type, readLocation(requireNotNull(e.fieldLocation(projectedReceiver))))
        is Construct -> ordered(e.values, e.type.layout.flattened) { construct(e.type, it, e.stack || e.manual) }
        is MachineCall -> ordered(e.args, force = e.args.size > 1) { machine(e, it) }
        is Address -> borrow(e)
        is Deref -> transfer(e.type, pointer(e.reference).deref())
        is Copy -> copyValue(e)
        is NewSequence -> newSequence(e)
        is SequenceCall -> sequenceCall(e)
        is ListView -> listView(e)
        is IntTable -> invoke("kzt_int_table", arrayOfZ(id("i32"), e.elements.map { num(it) }).addr(), num(program.tag(e.type)))
        is Pack -> pack(e)
        is Unpack -> unpack(e)
        is TypeTest -> typeTest(e)
        is VirtualCall -> virtualCall(e)
        is NewException -> exception(e)
        is ExceptionMessage -> message(e)
        is ExceptionCause -> invoke("kzt_cause", expression(e.throwable))
        is ExceptionView -> expression(e.throwable)
        is ExceptionName -> exceptionName(e)
        is Raise -> flow.fail(flow.note(expression(e.throwable), e.location, true))
        is Try -> flow.attempt(e)
        is Region -> region(e)
        is Manual -> manual(e)
        is LocalGc -> localGc(e)
        is Shared -> shared(e)
        is TextCall -> text(e)
        is Print -> ordered(listOf(e.text), force = managed) { (v) -> io(invoke("kzt_write", v, bool(e.newline))) }
        is ReadLine -> readLine(e)
        is ParallelInt -> parallel(e)
        is Synchronized -> synchronizedBlock(e)
        is AtomicAccess -> ordered(listOf(e.receiver) + e.operands, true) { atomic(e, it) }
        is StepTask -> stepTask(e)
    }

    fun transfer(type: KType, raw: Z) = if (program.sharedGc && type.tracked()) invoke("kzt_transfer", raw) else raw

    private fun pure(e: Expression): Boolean = when (e) {
        is IntegerLiteral, is BooleanLiteral, is Literal, UnitValue, is Read -> true
        is GetField -> pure(e.receiver)
        is Convert -> pure(e.value)
        is Binary -> e.op != Operator.DIVIDE && e.op != Operator.REMAINDER && pure(e.left) && pure(e.right)
        is Unary -> pure(e.value)
        else -> false
    }

    /** Give effectful operands explicit, rooted storage in Kotlin evaluation order. */
    fun ordered(args: List<Expression>, force: Boolean = false, combine: (List<Z>) -> Z): Z {
        if (!force && (args.size < 2 || args.all(::pure))) return combine(args.map(::expression))
        val label = temp()
        val locals = args.map { temp() }
        return ZBlock(buildList {
            args.forEachIndexed { i, arg ->
                add(letZ(locals[i], expression(arg)))
                addAll(protect(locals[i], arg.type))
            }
            add(leave(label, combine(locals.map(::id))))
        }, label)
    }
}
