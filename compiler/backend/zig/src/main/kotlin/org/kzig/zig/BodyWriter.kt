package org.kzig.zig

import org.kzig.ir.*
import org.kzig.core.SourceSpan
import org.kzig.ir.Function
import org.kzig.ir.Operator.*

internal class BodyWriter(
    private val program: Program,
    fn: Function,
    private val taskSlots: Map<Slot, String> = emptyMap(),
) {
    private val flow = ControlFlow(program, fn, ::temp, ::expression, ::statements, ::protectPending, ::protect)
    private val managed = program.localGc && (fn.symbol in program.allocatorUsers || program.effects[fn.symbol]?.maySuspend == true)
    private var rootCount = 0
    private val delayed = mutableMapOf<Slot, Int>()
    private val uninitialized = mutableMapOf<Slot, String>()
    private var next = 0

    fun frame(parameters: List<Slot>): List<String> {
        if (!managed) return emptyList()
        val binds = parameters.mapIndexedNotNull { i, slot ->
            if (!slot.read || !slot.type.tracked()) return@mapIndexedNotNull null
            val binding = if (slot.promoted) "kzt_arg_$i" else name(slot.name)
            "kzt_frame.bind(${rootCount++}, &$binding);"
        }
        if (rootCount == 0) return emptyList()
        return listOf(
            "var kzt_roots: [$rootCount]kzt_GC.Root = undefined;",
            "var kzt_frame: kzt_GC.Frame = undefined;",
            "kzt_frame.enter(kzt_current, &kzt_roots);",
            "defer kzt_frame.leave();",
        ) + binds
    }

    private fun protectPending(selected: String, value: KType, result: KType): List<String> {
        if (!managed) return emptyList()
        val root = rootCount++
        val payload = temp()
        return buildList {
            add("switch ($selected) {")
            add("    .failure => |*$payload| kzt_frame.bind($root, $payload),")
            if (value.tracked()) add("    .value => |*$payload| kzt_frame.bind($root, $payload),")
            if (result.tracked()) add("    .returned => |*$payload| kzt_frame.bind($root, $payload),")
            add("    else => {},")
            add("}")
            add("defer kzt_frame.clear($root);")
        }
    }

    private fun protect(binding: String, type: KType? = null): String {
        if (!managed || type?.tracked() == false) return ""
        val index = rootCount++
        return "\nkzt_frame.bind($index, &$binding);\ndefer kzt_frame.clear($index);"
    }

    private var context = "kzt_ctx"
    private val used = mutableSetOf<String>()
    val usesRootAllocator: Boolean get() = "kzt_ctx" in used
    private val allocator: String get() = context.also { used.add(it) }

    private fun inScope(name: String, value: Expression): String {
        val previous = context
        context = name
        return try { expression(value) } finally { context = previous }
    }

    private fun temp() = "kzt_${next++}"
    private fun nest(text: String) = text.prependIndent("    ")
    fun statements(body: List<Statement>): String = body.joinToString("\n") {
        val code = statement(it)
        if (program.sharedGc && !listOf(it).terminates()) "$code\nkzt_checkpoint();" else code
    }

    private fun statement(s: Statement): String {
        val location = when (s) {
            is Return -> s.location
            is Assign -> s.location
            is Let -> s.slot.source
            is SetField -> s.location
            is SetRef -> s.location
            is StartTask -> s.plan.location
            else -> null
        }
        return flow.site(location) { emitStatement(s) }
    }

    private fun emitStatement(s: Statement): String = when (s) {
        is StartTask -> startTask(s.plan, flow, ::expression)
        is Let if s.slot in taskSlots -> s.initializer?.let {
            "kzt_self.${taskSlots.getValue(s.slot)} = ${expression(it)};"
        }.orEmpty()
        is Assign if s.slot in taskSlots -> "kzt_self.${taskSlots.getValue(s.slot)} = ${expression(s.value)};"
        is Return -> if (s.value.type == Scalar.NEVER) terminalStatement(s.value, expression(s.value)) else flow.returns(expression(s.value)) + ";"
        is Let -> {
            val initial = s.initializer?.let(::expression) ?: "undefined"
            val kind = if (s.slot.written || s.initializer == null) "var" else "const"
            val binding = name(s.slot.name)
            val code = if (s.slot.promoted && s.initializer == null) {
                val flag = temp()
                uninitialized[s.slot] = flag
                "var $binding: *${type(s.slot.type)} = undefined;\nvar $flag = false;"
            } else if (s.slot.stack) {
                val obj = temp()
                val record = s.slot.type as RecordType
                val align = maxOf(4, record.layout.alignment)
                "var $obj: ${name(record.name)} align($align) = $initial;\nconst $binding = kzt_Ref.direct(&$obj);"
            } else if (s.slot.alias != null && s.slot.read) "const $binding = ${address(requireNotNull(s.slot.alias))};"
            else if (s.slot.promoted) "const $binding = ${flow.allocate("kzt_new(${type(s.slot.type)}, $allocator, $initial)")};"
            else if (!s.slot.read && !s.slot.written) {
                if (s.initializer == null) "" else "_ = @as(${type(s.slot.type)}, $initial);"
            }
            else "$kind $binding: ${type(s.slot.type)} = $initial;"
            if (s.slot.read && s.initializer != null) code + protect(binding, if (s.slot.promoted || s.slot.alias != null) null else s.slot.type)
            else if (managed && s.slot.read && (s.slot.type.tracked() || s.slot.promoted) && s.initializer == null) {
                val index = rootCount++
                delayed[s.slot] = index
                "$code\ndefer kzt_frame.clear($index);"
            } else code
        }
        is SetRef -> writeTo(Deref(s.reference, (s.reference.type as RefType).value), s.value)
        is SetField -> if (pure(s.value) && pure(s.receiver)) {
            val target = fieldAccess(s.receiver.type, expression(s.receiver), s.field)
            "$target = ${expression(s.value)};"
        } else writeTo(GetField(s.field, s.receiver), s.value)
        is Assign -> {
            val flag = uninitialized[s.slot]
            val binding = name(s.slot.name)
            val value = expression(s.value)
            val assignment = if (flag == null) "${expression(Read(s.slot))} = $value;" else {
                val saved = temp()
                val allocate = flow.allocate("kzt_new(${type(s.slot.type)}, $allocator, $saved)")
                "const $saved = $value;\nif (!$flag) { $binding = $allocate; $flag = true; } else { $binding.* = $saved; }"
            }
            assignment + (delayed[s.slot]?.let { "\nkzt_frame.bind($it, &$binding);" } ?: "")
        }
        is Evaluate -> when {
            s.value is Raise -> "${expression(s.value)};"
            s.value.type == Scalar.UNIT || s.value.type == Scalar.NEVER -> "(${expression(s.value)});"
            s.value is Read -> "_ = @as(${type(s.value.type)}, ${expression(s.value)});"
            else -> "_ = ${expression(s.value)};"
        }
        is Branch -> s.arms.mapIndexed { i, (condition, body) ->
            val prefix = if (i > 0 && condition == BooleanLiteral(true)) "" else "if (${expression(condition)}) "
            "$prefix{\n${nest(statements(body))}\n}"
        }.joinToString(" else ")
        is Loop -> {
            val condition = expression(s.condition)
            val body = flow.loop(s.body)
            if (s.testAfter) {
                val first = temp()
                "var $first = true;\nwhile ($first or $condition) {\n    $first = false;\n${nest(body)}\n}"
            } else "while ($condition) {\n${nest(body)}\n}"
        }
        is IntRangeLoop -> range(s)
        is Jump -> flow.jump(s) + ";"
    }

    /** Widen only the counter. The loop value is still an immutable i32. */
    private fun range(s: IntRangeLoop): String = buildString {
        val iterator = temp()
        val limit = temp()
        val compare = if (s.down) ">=" else if (s.inclusive) "<=" else "<"
        val step = if (s.down) "-=" else "+="
        appendLine("var $iterator: i64 = ${expression(s.first)};")
        appendLine("const $limit: i64 = ${expression(s.last)};")
        appendLine("while ($iterator $compare $limit) : ($iterator $step 1) {")
        if (s.slot.read) appendLine(nest(indexValue(s.slot, iterator)))
        appendLine(nest(flow.loop(s.body)))
        append("}")
    }

    private fun indexValue(slot: Slot, iterator: String): String {
        if (!slot.promoted) return "const ${name(slot.name)}: i32 = @intCast($iterator);"
        val allocated = flow.allocate("kzt_new(i32, $allocator, @as(i32, @intCast($iterator)))")
        return "const ${name(slot.name)} = $allocated;${protect(name(slot.name))}"
    }

    internal fun expression(e: Expression): String = when (e) {
        is ParallelInt -> ordered(listOf(e.count) + e.captures, force = true) { args ->
            val values = args.drop(1).joinToString(", ", ".{", "}")
            val call = "kzt_parallel(${name(e.symbol)}, $allocator, ${args.first()}, $values, ${program.profile.gcStress})"
            flow.call(call, site = e.location)
        }
        is Synchronized -> {
            val owner = name((e.lock.type as RecordType).name)
            val ref = temp()
            val guard = temp()
            val label = temp()
            val lines = listOf(
                "const $ref = ${expression(e.lock)};${protect(ref)}",
                "var $guard: kzt_Guard = undefined;",
                "$guard.enter($owner, $ref);",
                "defer $guard.leave();",
            ).joinToString("\n")
            val result = expression(e.body)
            if (e.body.type == Scalar.NEVER) "({\n${nest(lines)}\n${nest(terminalStatement(e.body, result))}\n})"
            else "$label: {\n${nest(lines)}\n${nest("break :$label $result;")}\n}"
        }
        is AtomicAccess -> ordered(listOf(e.receiver) + e.operands, force = true) { emitAtomic(e, it, ::temp) }
        is StepTask -> stepTask(e, flow, temp())
        is Read if e.slot in taskSlots -> "kzt_self.${taskSlots.getValue(e.slot)}.?"
        NullRef -> "kzt_Ref.none"
        is EmptyBox -> "kzt_Dyn.none"
        is MakeOptional -> e.value?.let { "${type(e.type)}.some(${expression(it)})" } ?: "${type(e.type)}.none"
        is RequirePresent -> if (!e.checked && e.value.type is OptionalType) "(${expression(e.value)}).payload"
            else ordered(listOf(e.value), force = true) { (ref) ->
                if (e.value.type is OptionalType) "(if ($ref.has) $ref.payload else ${flow.fault(ThrowableTypes.nullPointer)})"
                else if (e.value.type is DynamicType) "(if ($ref.tag == 0) ${flow.fault(ThrowableTypes.nullPointer)} else $ref)"
                else "(if ($ref.bits == 0) ${flow.fault(ThrowableTypes.nullPointer)} else $ref)"
            }
        is Shared -> shared(e)
        is LocalGc -> when (e.op) {
            GcOp.COLLECT -> "@as(i32, @intCast(kzt_current.?.collect(&.{})))"
            GcOp.LIVE -> "@as(i32, @intCast(kzt_current.?.stats.live))"
            GcOp.COLLECTIONS -> "@as(i32, @intCast(kzt_current.?.stats.collections))"
        }
        is Read -> name(e.slot.name) + if (e.slot.alias != null || e.slot.promoted || e.slot.receiver && e.slot.written) ".*" else ""
        is IntTable -> "kzt_int_table(&[_]i32{ ${e.elements.joinToString()} })"
        is IntegerLiteral -> "@as(i32, ${e.value})"
        is BooleanLiteral -> e.value.toString()
        UnitValue -> "{}"
        is NewException if e.format != null -> {
            val format = requireNotNull(e.format)
            val parts = format.fragments.joinToString(", ") { text ->
                "&[_]u16{ ${text.map { it.code }.joinToString()} }"
            }
            ordered(format.values, force = true) { args ->
                "kzt_sdk_error(${e.type.code}, &.{ $parts }, .{ ${args.joinToString()} })"
            }
        }
        is NewException -> {
            val message = e.message
            val text = when {
                message == null -> "null"
                message.type == TextType -> expression(message)
                else -> ordered(listOf(message), force = true) { (input) ->
                    "(if ($input.has) $input.payload else null)"
                }
            }
            "kzt_error(${e.type.code}, $text)"
        }
        is ExceptionMessage -> ordered(listOf(e.throwable), force = true) { (ex) ->
            val slice = temp()
            val result = type(e.type)
            val message = if (e.materializeAt == null) "$ex.message" else flow.allocate("kzt_sdk_message($ex, $allocator)")
            "(if ($message) |$slice| $result.some($slice) else $result.none)"
        }
        is Raise -> flow.fail(flow.note(expression(e.throwable), e.location, true))
        is Try -> flow.attempt(e)
        is Region -> region(e)
        is Manual -> {
            val input = expression(e.argument)
            val ref = (if (e.op == ManualOp.FREE) e.argument.type else e.type) as RefType
            val objectType = (ref.value as? RecordType)?.takeIf { it.identity }
            val subject = objectType?.let { name(it.name) } ?: type(ref.value)
            val create = if (objectType == null) "kzt_manualAlloc" else "kzt_manualObject"
            val release = if (objectType == null) "kzt_manualFree" else "kzt_manualObjectFree"
            when (e.op) {
                ManualOp.ALLOC -> flow.allocate("$create($subject, $input)")
                ManualOp.FREE -> "$release($subject, $input)"
                ManualOp.ATTACH -> "(kzt_attach($subject, $allocator, $input) catch ${flow.fault(ThrowableTypes.argument)})"
            }
        }
        is Address -> borrow(e)
        is Deref -> {
            val value = "${pointer(e.reference)}.*"
            if (program.sharedGc && e.type.tracked()) "kzt_transfer($value)" else value
        }
        is ReadOnly -> expression(e.reference)
        is Print -> ordered(listOf(e.text), force = managed) { (text) ->
            io("kzt_write($text, ${e.newline})")
        }
        is ReadLine -> {
            val input = io("kzt_readLine($allocator)")
            val value = temp()
            if (!e.nullable) "($input orelse ${flow.fault(ThrowableTypes.eof)})"
            else "(if ($input) |$value| ${type(e.type)}.some($value) else ${type(e.type)}.none)"
        }
        is MonotonicNanos -> "kzt_nanos()"
        is TextCall -> text(e)
        is Literal -> if (e.type == TextType) {
            val units = (e.value as String).map { it.code }.joinToString()
            "(comptime kzt_Text.from(&[_]u16{ $units }))"
        } else numericLiteral(e)
        is Convert -> convert(e)
        is Hash -> ordered(listOf(e.value), force = true) { (value) -> hashCodeOf(e.value.type, value) }
        is Equal if e.left is MakeOptional && (e.left as MakeOptional).value == null ->
            "(!(${expression(e.right)}).has)"
        is Equal if e.right is MakeOptional && (e.right as MakeOptional).value == null ->
            "(!(${expression(e.left)}).has)"
        is Equal -> ordered(listOf(e.left, e.right), force = e.left.type is OptionalType) { (a, b) ->
            equality(e.left.type, a, b, e.byIdentity, e.ieee)
        }
        is Pack -> {
            val concrete = e.value.type
            val raw = expression(e.value)
            val tag = program.tag(concrete)
            if (concrete.byReference) "kzt_Dyn.reference($raw, $tag)"
            else "kzt_Dyn.boxed(${flow.allocate("kzt_new(${type(concrete)}, $allocator, $raw)")}, $allocator, $tag)"
        }
        is Unpack -> ordered(listOf(e.value), force = true) { (obj) ->
            val target = e.target
            val selected = if (target is DynamicType) obj else program.unpack(target, obj)
            val raw = if (program.sharedGc && target.tracked()) "kzt_transfer($selected)" else selected
            val cast = if (e.type is OptionalType) "${type(e.type)}.some($raw)" else raw
            val failure = when (e.mode) {
                CastMode.SAFE -> "${type(e.type)}.none"
                CastMode.NULLABLE -> "(if ($obj.tag == 0) ${type(e.type)}.none else ${flow.fault(ThrowableTypes.cast)})"
                CastMode.REQUIRED -> "(if ($obj.tag == 0) ${flow.fault(ThrowableTypes.nullPointer)} else ${flow.fault(ThrowableTypes.cast)})"
            }
            "(if (${program.test(target, obj)}) $cast else $failure)"
        }
        is TypeTest -> {
            val source = e.value.type
            if (source is ExceptionType && e.target is ExceptionType) ordered(listOf(e.value), force = true) { (obj) ->
                flow.matches("$obj.code", e.target as ExceptionType)
            } else if (source is DynamicType) ordered(listOf(e.value), force = true) { (obj) ->
                val test = program.test(e.target, obj)
                if (e.acceptsNull) "($obj.tag == 0 or $test)" else test
            } else {
                val actual = (source as? OptionalType)?.payload ?: source
                val result = e.target == ANY || e.target == actual || (actual is RecordType && e.target in actual.interfaces)
                val label = temp()
                val arg = expression(e.value)
                when {
                    source is OptionalType -> "(if (($arg).has) $result else ${e.acceptsNull})"
                    source is RefType || source is RecordType && source.identity ->
                        "(if (($arg).bits != 0) $result else ${e.acceptsNull})"
                    else -> "$label: { _ = @as(${type(source)}, $arg); break :$label $result; }"
                }
            }
        }
        is VirtualCall -> ordered(e.args, force = true) { args ->
            val obj = args.first()
            val arms = e.targets.map { (target, symbol) ->
                val impl = program.functions.first { it.symbol == symbol }
                // Mutating a value through an interface updates the boxed
                // copy. Identity classes keep their ordinary reference.
                val self = if (!target.identity && impl.parameters.first().written) {
                    "kzt_cast(*${type(target)}, $obj, ${program.tag(target)})"
                } else program.unpack(target, obj)
                val values = listOf(self) + args.drop(1)
                val invocation = call(symbol, values, e.location)
                val body = if (target.identity && program.sharedGc) {
                    val label = temp()
                    "$label: { const kzt_raw = @intFromPtr($obj.ptr); if (kzt_raw & 3 == 2) kzt_touch(kzt_raw & ~@as(usize, 3)); break :$label $invocation; }"
                } else invocation
                "${program.tag(target)} => $body,"
            }
            "switch ($obj.tag) {\n${nest(arms.joinToString("\n"))}\n    else => @trap(),\n}"
        }
        is ListView -> ordered(listOf(e.original), force = true) { (owner) ->
            val item = (e.original.type as SequenceType).element
            val payload = (item as? OptionalType)?.payload ?: item
            flow.allocate("kzt_list_view(${type(item)}, ${payload.byReference}, ${program.tag(payload)}, $allocator, $owner)")
        }
        is NewSequence -> newSequence(e)
        is SequenceCall -> sequenceCall(e)
        is Construct -> ordered(e.values) { construct(e.type, it, e.stack || e.manual) }
        is Copy -> copy(e)
        is GetField -> {
            val raw = fieldAccess(e.receiver.type, expression(e.receiver), e.field)
            if (program.sharedGc && e.type.tracked()) "kzt_transfer($raw)" else raw
        }
        is Call -> {
            val target = program.functions.first { it.symbol == e.symbol }
            val byAddress = target.member && target.parameters.first().written
            if (byAddress) {
                val self = temp()
                val label = temp()
                val args = ordered(e.arguments.drop(1)) { rest -> call(e.symbol, listOf(self) + rest, e.location) }
                atLocation(e.arguments.first()) { ptr, _ ->
                    val binding = "const $self = $ptr;${protect(self)}"
                    "$label: {\n${nest(binding)}\n    break :$label $args;\n}"
                }
            } else {
                // Evaluate expressions while the caller still has its lease,
                // before parking around a blocking external routine.
                val stage = target.linkage == Linkage.EXTERNAL &&
                    ((program.sharedGc && !target.isolated) || target.parameters.any { it.cBuffer })
                ordered(e.arguments, force = stage && e.arguments.isNotEmpty()) { args -> call(e.symbol, args, e.location) }
            }
        }
        is Binary -> ordered(listOf(e.left, e.right)) { (a, b) -> binary(e, a, b, flow) }
        is Unary -> {
            val raw = expression(e.value)
            when (e.op) {
                UnaryOp.NEGATE -> if (e.type.floating) "(-$raw)" else "(-%$raw)"
                UnaryOp.NOT -> "(!${raw})"
                UnaryOp.INV -> "(~${raw})"
            }
        }
        is MachineCall -> ordered(e.args, force = e.args.size > 1) { machineCall(e, it) }
        is Choice -> e.arms.mapIndexed { i, (condition, value) ->
            val prefix = if (i == e.arms.lastIndex && condition == BooleanLiteral(true)) "" else "if (${expression(condition)}) "
            prefix + expression(value)
        }.joinToString(" else ", "(", ")")
        is Block -> {
            val label = temp()
            val body = flow.inlineBlock(e.inlineTarget, label) { statements(e.statements) }
            if (e.statements.terminates()) (if (e.inlineTarget != null) "$label: " else "") + "{\n${nest(body)}\n}"
            else if (e.value.type == Scalar.NEVER) {
                val code = expression(e.value)
                val terminal = if (e.value is Raise || e.value is Exit) code else "($code)"
                "{\n${nest(body)}\n${nest(terminal)};\n}"
            }
            else "$label: {\n${nest(body)}\n    break :$label ${expression(e.value)};\n}"
        }
        is Exit -> statement(e.statement).removeSuffix(";")
    }

    private fun io(code: String): String {
        val failure = temp()
        return "($code catch |$failure| switch ($failure) { error.OutOfMemory => ${flow.fault(ThrowableTypes.memory)}, " +
            "else => ${flow.fault(ThrowableTypes.state)} })"
    }

    private fun text(e: TextCall): String = ordered(e.args, force = e.op == TextOp.PART || managed && e.args.any { it.type.tracked() }) { args ->
        val first = "(${args[0]})"
        fun checked(code: String, kind: ExceptionType): String {
            val error = temp()
            return "($code catch |$error| switch ($error) { error.OutOfMemory => ${flow.fault(ThrowableTypes.memory)}, " +
                "else => ${flow.fault(kind)} })"
        }
        when (e.op) {
            TextOp.LENGTH -> "$first.size()"
            TextOp.EMPTY -> "($first.size() == 0)"
            TextOp.BLANK -> "$first.blank()"
            TextOp.COMPARE -> "$first.compare(${args[1]})"
            TextOp.DYNAMIC -> checked("kzt_Display.render($allocator, $first)", ThrowableTypes.state)
            TextOp.TRIM -> flow.allocate("$first.trimmed($allocator)")
            TextOp.PARSE -> {
                val target = e.type
                val scalar = (target as? OptionalType)?.payload ?: target
                val radix = args.getOrNull(1)
                val parse = "kzt_parseInteger(${type(scalar)}, $first, ${radix ?: "10"})"
                val result = if (target is OptionalType) {
                    val value = temp()
                    "(if ($parse) |$value| ${type(target)}.some($value) else ${type(target)}.none)"
                } else "($parse orelse ${flow.fault(ThrowableTypes.numberFormat)})"
                if (radix == null) result else
                    "(if ($radix < 2 or $radix > 36) ${flow.fault(ThrowableTypes.argument)} else $result)"
            }
            TextOp.GET -> checkedIndex(first, args[1], "$first.get(${args[1]})")
            TextOp.CONCAT -> flow.allocate("$first.concat($allocator, ${args[1]})")
            TextOp.SCALAR -> {
                // u16 denotes a character in kzt_Text.scalar. Widen UShort
                // before rendering it as a number.
                val number = if (e.args[0].type == Scalar.USHORT) "@as(u32, $first)" else first
                flow.allocate("kzt_Text.scalar($number, $allocator)")
            }
            TextOp.PART -> checked("$first.part($allocator, ${args[1]}, ${args.getOrNull(2) ?: "$first.size()"})", ThrowableTypes.bounds)
            TextOp.CHARS -> "kzt_sequence_handle(${flow.allocate("$first.chars(kzt_Seq(u16), $allocator)")})"
            TextOp.FROM_CHARS -> if (args.size == 1) {
                flow.allocate("kzt_Text.fromChars($first.ptr(kzt_Seq(u16)), $allocator)")
            } else checked("kzt_Text.fromCharRange($first.ptr(kzt_Seq(u16)), $allocator, ${args[1]}, ${args[2]})", ThrowableTypes.bounds)
            TextOp.READ_UTF8 -> checked("kzt_Text.read($allocator, $first, ${args[1]})", ThrowableTypes.argument)
            TextOp.WRITE_UTF8 -> checked("$first.write($allocator, ${args[1]}, ${args[2]})", ThrowableTypes.argument)
        }
    }

    private fun shared(e: Shared): String {
        val arg = e.argument?.let(::expression)
        val id = e.subject?.let { program.records.indexOf(it) + 1 }
        fun checked(operation: String): String {
            val failure = temp()
            return "($operation catch |$failure| switch ($failure) { error.OutOfMemory => ${flow.fault(ThrowableTypes.memory)}, " +
                "else => ${flow.fault(ThrowableTypes.state)} })"
        }
        return when (e.op) {
            SharedOp.WEAK -> checked("kzt_make_weak($arg, $id)")
            SharedOp.OPEN_WEAK -> checked("kzt_open_weak($arg, $id)")
            SharedOp.RELEASE_WEAK -> "kzt_release_weak($arg)"
            SharedOp.ROOT -> checked("kzt_register_root($arg, $id)")
            SharedOp.OPEN -> checked("kzt_open_root($arg, $id)")
            SharedOp.TOKEN -> "@as(i64, @bitCast(($arg).token()))"
            SharedOp.RELEASE -> "kzt_release_root($arg)"
            SharedOp.COLLECT -> flow.allocate("kzt_shared_collect()")
            SharedOp.LIVE -> "kzt_shared_live()"
        }
    }

    private fun region(e: Region): String {
        when (e.kind) {
            RegionKind.LOCAL -> return inScope(if (program.localGc) "kzt_current.?.allocator()" else "kzt_ctx", e.body)
            RegionKind.GLOBAL -> {
                val label = temp()
                val body = inScope("kzt_world.heap.allocator()", e.body)
                if (e.body.type == Scalar.NEVER) {
                    return "({\n    kzt_thread.?.enter() catch @trap();\n    defer kzt_thread.?.leave();\n" +
                        nest(terminalStatement(e.body, body)) + "\n})"
                }
                return "$label: {\n    kzt_thread.?.enter() catch @trap();\n    defer kzt_thread.?.leave();\n" +
                    nest("break :$label $body;") + "\n}"
            }
            RegionKind.MANUAL -> return inScope("kzt_manualAllocator()", e.body)
            else -> Unit
        }
        val label = temp()
        val pool = temp()
        val inner = temp()
        val snapshot = e.snapshot
        if (snapshot?.binding?.type?.tracked() == true) used.add(inner)
        val computation = inScope(inner, e.body)
        val strict = e.kind == RegionKind.STRICT
        val statements = buildList {
            if (inner in used) {
                if (strict) {
                    val bytes = temp()
                    val buffer = e.buffer
                    if (buffer == null) {
                        add("var $bytes: [${e.capacity}]u8 align(16) = undefined;")
                        add("var $pool = kzt_std.heap.FixedBufferAllocator.init(&$bytes);")
                    } else {
                        add("const $bytes = kzt_buffer(${expression(buffer)}, ${e.capacity}) catch ${flow.fault(ThrowableTypes.argument)};")
                        add("var $pool = kzt_std.heap.FixedBufferAllocator.init($bytes);")
                    }
                } else add("var $pool = kzt_std.heap.ArenaAllocator.init(kzt_backing());")
                add("const $inner = $pool.allocator();")
            }
            if (inner !in used && e.buffer != null) add("_ = kzt_buffer(${expression(requireNotNull(e.buffer))}, ${e.capacity}) catch ${flow.fault(ThrowableTypes.argument)};")
            add("kzt_trace(1);")
            add("defer kzt_trace(2);")
            if (!strict && inner in used) add("defer $pool.deinit();")
            if (snapshot != null) {
                val slot = snapshot.binding
                val repr = type(slot.type)
                val source = expression(snapshot.source)
                val copy = if (slot.type.tracked()) {
                    val helper = program.snapshotName(slot.type)
                    flow.allocate("kzt_Snapshot.copy($repr, $source, $inner, $helper)")
                } else source
                if (slot.read) add("const ${name(slot.name)}: $repr = $copy;")
                else add("_ = @as($repr, $copy);")
            }
            val calculated = if (strict) {
                val isolated = temp()
                val pause = if (program.sharedGc) {
                    val saved = temp()
                    "    const $saved = kzt_Pause.begin(true);\n    defer $saved.end();\n"
                } else ""
                val prologue = "${pause}    kzt_trace(3);\n    defer kzt_trace(4);"
                if (e.body.type == Scalar.NEVER) "({\n$prologue\n${nest(terminalStatement(e.body, computation))}\n})"
                else "$isolated: {\n$prologue\n${nest("break :$isolated $computation;")}\n}"
            } else computation
            val input = e.result
            val callback = e.complete
            if (e.body.type == Scalar.NEVER) {
                add(if (strict) "$calculated;" else terminalStatement(e.body, calculated))
            } else if (input == null || callback == null) {
                add("break :$label $calculated;")
            } else {
                if (input.read) add("const ${name(input.name)} = $calculated;${protect(name(input.name), input.type)}") else add("_ = @as(${type(input.type)}, $calculated);")
                add("kzt_trace(7);")
                add("break :$label ${expression(callback)};")
            }
        }
        if (e.body.type == Scalar.NEVER) return "({\n${nest(statements.joinToString("\n"))}\n})"
        return "$label: {\n${nest(statements.joinToString("\n"))}\n}"
    }

    private fun writeTo(target: Expression, value: Expression): String {
        val addr = temp()
        val label = temp()
        val update = atLocation(target, replacing = target is Deref) { pointer, _ ->
            val body = "const $addr = $pointer;${protect(addr)}\n$addr.* = ${expression(value)};"
            "$label: {\n${nest(body)}\n    break :$label;\n}"
        }
        return "($update);"
    }

    private fun borrow(value: Address): String {
        val source = value.storage
        if (source is Deref) return expression(source.reference)
        return atLocation(source) { ptr, owner ->
            when {
                owner != null -> flow.allocate("kzt_Ref.init($allocator, $ptr, $owner.domain(), $owner.addressOf())")
                value.direct && value.storage.rootSlot()?.promoted != true -> "kzt_Ref.direct($ptr)"
                else -> flow.allocate("kzt_borrow($allocator, $ptr)")
            }
        }
    }

    private fun sequencePointer(sequence: KType, handle: String): String =
        "($handle).ptr(kzt_Seq(${type((sequence as SequenceType).element)}))"

    private fun address(value: Expression): String = atLocation(value) { ptr, _ -> ptr }

    /** Project through inline records without materializing a copy. A fixed array
     * owns the element scanner, so an interior borrow must retain its sequence
     * handle even when the final pointer happens to be naturally aligned. */
    private fun atLocation(value: Expression, replacing: Boolean = false, use: (String, String?) -> String): String = when (value) {
        is Deref -> use(pointer(value.reference, replacing), null)
        is GetField -> if (value.receiver.type.byReference) {
            use("&(${fieldAccess(value.receiver.type, expression(value.receiver), value.field)})", null)
        } else atLocation(value.receiver) { base, owner ->
            use("&($base).${name(value.field.name)}", owner)
        }
        is SequenceCall if value.op == SequenceOp.GET -> ordered(value.args, force = true) { (array, index) ->
            val receiver = sequencePointer(value.args.first().type, array)
            val ptr = checkedIndex(receiver, index, "$receiver.slot($index)", value.boundsFailure)
            use(ptr, array)
        }
        else -> use("&(${expression(value)})", null)
    }

    private fun pointer(ref: Expression, replacing: Boolean = false): String {
        val target = type((ref.type as RefType).value)
        fun direct(value: Expression?): Boolean = when (value) {
            is Address -> value.direct && value.storage.rootSlot()?.promoted != true
            is ReadOnly -> direct(value.reference)
            is Read -> direct(value.slot.refSource)
            else -> false
        }
        val code = expression(ref)
        if (program.sharedGc && (ref.type as RefType).mayHoldRoot && !direct(ref)) {
            val label = temp()
            val r = temp()
            // Widening to Ref, MemoryRef or ReadOnlyRef does not erase the
            // descriptor's version or turn a root into a replaceable slot.
            val invalid = if (replacing) "$r.token() != 0"
                else "$r.token() != 0 and !kzt_world.valid(@bitCast($r.token()))"
            return "$label: { const $r = $code; if ($invalid) " +
                "${flow.fault(ThrowableTypes.state)}; break :$label $r.ptr($target); }"
        }
        return if (direct(ref)) "@as(*$target, @ptrFromInt(($code).bits))" else "($code).ptr($target)"
    }

    private fun call(symbol: String, args: List<String>, site: SourceSpan): String {
        val target = program.functions.first { it.symbol == symbol }
        val fallible = symbol in program.throwing
        val context = if (symbol in program.allocatorArguments && (target.linkage == Linkage.INTERNAL || fallible)) listOf(allocator) else emptyList()
        val callee = if (fallible && target.linkage == Linkage.EXPORT) "kzt_body_$symbol" else symbol
        val setup = mutableListOf<String>()
        val values = if (target.linkage != Linkage.EXTERNAL) args else args.flatMapIndexed { i, value ->
            val slot = target.parameters[i]
            val ref = slot.type as? RefType
            when {
                slot.cBuffer -> {
                    val buffer = temp()
                    val length = temp()
                    val data = temp()
                    val qualifier = if (slot.readOnly) "const " else ""
                    val element = type((slot.type as SequenceType).element)
                    setup += "const $buffer = ${sequencePointer(slot.type, value)};"
                    setup += "const $length = $buffer.size();"
                    setup += "const $data: ?[*]$qualifier$element = if ($length == 0) null else $buffer.items.ptr;"
                    listOf(data, length)
                }
                ref != null -> listOf("($value).raw(${type(ref.value)})")
                else -> listOf(value)
            }
        }
        val code = "${name(callee)}(${(context + values).joinToString()})"
        if (program.sharedGc && target.linkage == Linkage.EXTERNAL && !target.isolated) {
            val paused = temp()
            setup += "const $paused = kzt_Pause.begin(false);"
            setup += "defer $paused.end();"
        }
        if (setup.isNotEmpty()) {
            val label = temp()
            setup += "break :$label $code;"
            return "$label: {\n${nest(setup.joinToString("\n"))}\n}"
        }
        return if (fallible) flow.call(code, target.result == Scalar.NEVER, site) else code
    }

    private fun newSequence(e: NewSequence): String {
        val seq = temp()
        val label = temp()
        val element = type(e.type.element)
        val filled = e.type.kind == SequenceKind.ARRAY || e.elements != null || e.initializer != null
        val err = temp()
        val invalid = if (e.type.kind == SequenceKind.ARRAY) ThrowableTypes.negativeSize else ThrowableTypes.argument
        val init = "(kzt_Seq($element).init($allocator, ${expression(e.size)}, $filled) catch |$err| " +
            "if ($err == error.NegativeLength) ${flow.fault(invalid)} else ${flow.fault(ThrowableTypes.memory)})"
        if (!filled) return "kzt_sequence_handle($init)"
        val values = e.elements
        val body = buildString {
            appendLine("const $seq = $init;${protect(seq)}")
            if (values != null) {
                values.forEachIndexed { index, value ->
                    appendLine("$seq.items[$index] = ${expression(value)};")
                    appendLine("$seq.len += 1;")
                }
            } else if (e.initializer != null) {
                val dest = temp()
                val index = temp()
                val slot = e.index
                if (slot?.read == true) {
                    appendLine("for ($seq.items, 0..) |*$dest, $index| {")
                    appendLine(nest(indexValue(slot, index)))
                } else appendLine("for ($seq.items) |*$dest| {")
                appendLine(nest("$dest.* = ${expression(requireNotNull(e.initializer))};"))
                appendLine("    $seq.len += 1;")
                appendLine("}")
            } else {
                val zero = if (e.type.element == Scalar.BOOL) "false" else "0"
                appendLine("@memset($seq.items, $zero);")
                appendLine("$seq.len = $seq.items.len;")
            }
            append("break :$label kzt_sequence_handle($seq);")
        }
        return "$label: {\n${nest(body)}\n}"
    }

    private fun checkedIndex(receiver: String, index: String, access: String, failure: ExceptionType = ThrowableTypes.arrayBounds): String =
        "(if ($index < 0 or $index >= $receiver.size()) ${flow.fault(failure)} else $access)"

    private fun sequenceCall(e: SequenceCall): String = ordered(e.args, force = managed && e.op in setOf(SequenceOp.REVERSE, SequenceOp.COPY, SequenceOp.ADD)) { args ->
        val receiver = sequencePointer(e.args.first().type, args.first())
        val params = args.drop(1).joinToString()
        when (e.op) {
            SequenceOp.GET -> {
                val get = if ((e.args.first().type as SequenceType).projectsElements) {
                    flow.allocate("$receiver.projectedGet($params, $allocator)")
                } else "$receiver.get($params)"
                val result = checkedIndex(receiver, args[1], get, e.boundsFailure)
                if (program.sharedGc && e.type.tracked()) "kzt_transfer($result)" else result
            }
            SequenceOp.SET -> checkedIndex(receiver, args[1], "$receiver.set($params)")
            SequenceOp.REPLACE -> checkedIndex(receiver, args[1], "$receiver.replace($params)")
            SequenceOp.ADD -> flow.allocate("$receiver.add($params)")
            SequenceOp.SIZE -> "$receiver.size()"
            SequenceOp.REVERSE -> "kzt_sequence_handle(${flow.allocate("$receiver.reverse($allocator)")})"
            SequenceOp.COPY -> "kzt_sequence_handle(${flow.allocate("$receiver.duplicate($allocator)")})"
            SequenceOp.STRIDE -> {
                val label = temp()
                "$label: { _ = $receiver.size(); break :$label @as(i32, @sizeOf(@TypeOf($receiver.items[0]))); }"
            }
        }
    }

    private fun construct(record: RecordType, args: List<String>, stack: Boolean = false): String {
        val fields = record.fields.zip(args).joinToString { (field, arg) -> ".${name(field.name)} = $arg" }
        val id = name(record.name)
        val value = "$id{ $fields }"
        return if (record.identity && !stack) flow.allocate("kzt_object($id, $allocator, $value)") else value
    }

    private fun copy(e: Copy): String {
        // The receiver is evaluated exactly once, even when all fields are replaced.
        val label = temp()
        val src = temp()
        val lines = mutableListOf<String>()
        if (e.values.any { it == null }) lines += "const $src = ${expression(e.receiver)};${protect(src, e.receiver.type)}"
        else lines += "_ = @as(${type(e.receiver.type)}, ${expression(e.receiver)});"
        val supplied = e.values.map { value ->
            value?.let { temp().also { local -> lines += "const $local = ${expression(value)};${protect(local, value.type)}" } }
        }
        val args = e.type.fields.mapIndexed { i, field -> supplied[i] ?: fieldAccess(e.type, src, field) }
        return "$label: {\n${nest(lines.joinToString("\n"))}\n    break :$label ${construct(e.type, args)};\n}"
    }

    private fun convert(e: Convert): String {
        val from = e.value.type as Scalar
        val to = e.type as Scalar
        if (from.floating && !to.floating) {
            return ordered(listOf(e.value), force = true) { (local) -> castNumber(local, from, to) }
        }
        return castNumber(expression(e.value), from, to)
    }

    private fun pure(e: Expression): Boolean = when (e) {
        is IntegerLiteral, is BooleanLiteral, is Literal, UnitValue, is Read -> true
        is GetField -> pure(e.receiver)
        is Convert -> pure(e.value)
        is Binary -> e.op != DIVIDE && e.op != REMAINDER && pure(e.left) && pure(e.right)
        is Unary -> pure(e.value)
        else -> false
    }

    /** Zig does not serve as our sequencing contract. Evaluate each argument once, left to right. */
    private fun ordered(args: List<Expression>, force: Boolean = false, combine: (List<String>) -> String): String {
        if (!force && (args.size < 2 || args.all(::pure))) return combine(args.map(::expression))
        val label = temp()
        val locals = args.map { temp() }
        val lines = args.mapIndexed { i, arg -> "const ${locals[i]} = ${expression(arg)};${protect(locals[i], arg.type)}" }
        return "$label: {\n${nest(lines.joinToString("\n"))}\n    break :$label ${combine(locals)};\n}"
    }
}
