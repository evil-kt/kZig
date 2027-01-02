package org.kzig.zig

import org.kzig.core.ZigNominal
import org.kzig.ir.*
import org.kzig.ir.ZigOp.*
import org.kzig.zig.ZigNode.*

/** Projected types use Zig's own ABI. Markers are consumed at compile time. */
internal fun projectionType(type: ZigNative): Z {
    val raw: Z = when (type.kind) {
        NativeKind.NAMED -> requireNotNull(type.declaration).let { decl ->
            val module = invoke("@import", string(decl.file))
            val function = decl.errorOf
            val path = decl.typePath
            if (decl.nativeKind == ZigNominal.FACTORY) {
                Invoke(module.dot(name(decl.name)), type.arguments.map(::ty))
            } else if (path != null) {
                val member = module.dot(name(path.member))
                val root = if (path.function) invoke("@TypeOf", member) else member
                path.steps.fold(root) { type, step ->
                    val field = invoke("@typeInfo", type).dot(name(step.kind)).dot(step.field)
                    val value = step.index?.let { field.at(num(it)) } ?: field
                    if (step.optional) value.present() else value
                }
            } else if (function == null) module.dot(name(decl.name)) else {
                val info = invoke("@typeInfo", invoke("@TypeOf", module.dot(name(function))))
                val result = info.dot(name("fn")).dot("return_type").present()
                invoke("@typeInfo", result).dot("error_union").dot("error_set")
            }
        }
        NativeKind.ARRAY -> ArrayType(num(type.number), ty(type.element))
        NativeKind.POINTER, NativeKind.SLICE -> {
            val p = requireNotNull(type.pointer)
            if (p.sentinel == null && !p.allowZero && !p.volatile && p.addressSpace == null && p.size != PointerSize.C) {
                ZPtr(ty(type.element), when (p.size) {
                    PointerSize.SINGLE -> "*"
                    PointerSize.MANY -> "[*]"
                    else -> "[]"
                }, p.readOnly, p.alignment?.let(::num))
            } else {
                val attrs = buildList {
                    if (p.readOnly) add(name("const") to bool(true))
                    if (p.allowZero) add(name("allowzero") to bool(true))
                    if (p.volatile) add(name("volatile") to bool(true))
                    p.alignment?.let { add(name("align") to num(it)) }
                    p.addressSpace?.let { add(name("addrspace") to tag(name(it))) }
                }
                val size = if (p.size == PointerSize.SINGLE) "one" else p.size.name.lowercase()
                invoke("@Pointer", tag(size), record(null, attrs), ty(type.element), p.sentinel?.let(::num) ?: id("null"))
            }
        }
        NativeKind.INT -> id("i${type.number}")
        NativeKind.UINT -> id("u${type.number}")
        NativeKind.FLOAT -> id("f${type.number}")
        NativeKind.OPAQUE -> id("anyopaque")
        NativeKind.ERROR -> id("anyerror")
        NativeKind.RESULT -> ty(type.arguments.last()).op("!", ty(type.element))
        NativeKind.TYPE -> id("type")
        NativeKind.LENGTH -> num(type.number)
        NativeKind.FUNCTION, NativeKind.CLOSURE -> {
            val args = type.arguments.dropLast(1)
            val attrs = if (type.cFunction) fields(name("callconv") to tag("c")) else fields()
            val signature = invoke("@Fn", tuple(args.map(::ty)).addr(), tuple(args.map { fields() }).addr(),
                ty(type.arguments.last()), attrs)
            if (type.kind == NativeKind.CLOSURE) invoke("kzt_ZigClosure", signature)
            else ZPtr(signature, readOnly = true)
        }
    }
    return if (type.nullable) Prefix("?", raw) else raw
}

private fun AstBody.resultQuery(e: Projected, args: List<Z>): Z {
    val label = temp()
    val error = temp()
    val onError = when (e.op) {
        ERROR_OR_NULL -> cast(ty(e.type), id(error))
        IS_ERROR -> if (args.size > 1) id(error).eq(args[1]) else bool(true)
        else -> bool(false)
    }
    val onSuccess = if (e.op == ERROR_OR_NULL) cast(ty(e.type), id("null")) else bool(e.op == IS_OK)
    val capture = error.takeIf { e.op == ERROR_OR_NULL || args.size > 1 }
    return ZBlock(listOf(id("_").assign(args.first().catching(leave(label, onError), capture)), leave(label, onSuccess)), label).group()
}

private fun AstBody.nativeIndex(e: Projected): Z {
    val receiver = e.args[0]
    val type = receiver.type as ZigNative
    val index = e.args[1]
    val checked = type.kind == NativeKind.SLICE || type.kind == NativeKind.ARRAY && index !is IntegerLiteral
    fun access(base: Z, i: Z): Z {
        val element = base.at(invoke("@intCast", i))
        return if (e.op == GET) element else block(element.assign(expression(e.args.last()))).group()
    }
    if (!checked) return access(expression(receiver).group(), expression(index))
    val label = temp()
    val base = temp()
    val i = temp()
    val byAddress = type.kind == NativeKind.ARRAY && e.op == SET
    val input = expression(receiver)
    val target = if (byAddress) id(base).deref() else id(base)
    return ZBlock(listOf(
        letZ(base, if (byAddress) input.group().addr() else input),
        letZ(i, expression(index)),
        ZIf(id(i).op("<", num(0)).op("or", cast("usize", invoke("@intCast", id(i))).op(">=", target.dot("len"))),
            flow.fault(ThrowableTypes.arrayBounds)),
        leave(label, access(target, id(i))),
    ), label).group()
}

internal fun AstBody.projected(e: Projected): Z {
    fun arg() = expression(e.args.first())
    fun store(place: Z) = block(place.assign(expression(e.args.last()))).group()
    return when (e.op) {
        ARRAY -> ordered(e.args) { ZInit(ty(e.type), it) }
        GET, SET -> nativeIndex(e)
        SIZE, LEN -> {
            val len = arg().group().dot("len")
            if (e.op == SIZE) cast("i32", invoke("@intCast", len)) else cast("u64", len)
        }
        VALUE -> arg().group().deref()
        WRITE -> store(arg().group().deref())
        CONST, SUCCESS, FAILURE -> cast(ty(e.type), arg())
        NULL -> cast(ty(e.type), id("null"))
        PRESENT -> invoke("@intFromPtr", arg()).eq(num(0)).group()
        SLICE_PTR -> arg().group().dot("ptr")
        UNREACHABLE -> id("unreachable")
        UNWRAP -> arg().group().op("orelse", if (e.member == "checked") flow.fault(ThrowableTypes.nullPointer) else id("unreachable")).group()
        NUMERIC, CONVERT -> {
            val from = e.args.single().type
            val fromFloat = from.floating || (from as? ZigNative)?.kind == NativeKind.FLOAT
            val toFloat = e.type.floating || (e.type as? ZigNative)?.kind == NativeKind.FLOAT
            if (fromFloat || toFloat) {
                if (fromFloat && !toFloat) invoke("@import", string("std")).dot("math").call("lossyCast", ty(e.type), arg())
                else cast(ty(e.type), invoke(if (fromFloat) "@floatCast" else "@floatFromInt", arg()))
            } else {
                // Integer conversions retain the low bits on narrowing and
                // sign-extend signed values on widening in all build modes.
                fun bits(t: KType) = (t as? ZigNative)?.number ?: (t as Scalar).bytes * 8
                fun unsigned(t: KType) = t.unsigned || (t as? ZigNative)?.kind == NativeKind.UINT
                val width = bits(e.type)
                val sign = if (unsigned(from)) "u" else "i"
                val value = when {
                    bits(from) > width -> cast("$sign$width", invoke("@truncate", arg()))
                    bits(from) < width -> cast("$sign$width", arg())
                    else -> arg()
                }
                if (unsigned(from) == unsigned(e.type)) value else cast(ty(e.type), invoke("@bitCast", value))
            }
        }
        PLUS, MINUS, TIMES -> ordered(e.args) { (a, b) ->
            val op = when (e.op) { PLUS -> "+"; MINUS -> "-"; else -> "*" }
            a.op(if ((e.type as ZigNative).kind == NativeKind.FLOAT) op else "$op%", b).group()
        }
        TYPE -> ty(requireNotNull(e.subject))
        SIZE_OF, ALIGN_OF -> {
            val value = cast("i32", invoke(if (e.op == SIZE_OF) "@sizeOf" else "@alignOf", ty(requireNotNull(e.subject))))
            if (e.args.isEmpty()) value else {
                val label = temp()
                ZBlock(listOf(id("_").assign(arg()), leave(label, value)), label)
            }
        }
        IS_OK, IS_ERROR, ERROR_OR_NULL -> ordered(e.args, e.args.size > 1) { resultQuery(e, it) }
        DEFAULT -> ordered(e.args, true) { (r, other) -> r.catching(other).group() }
        RECOVER -> arg().catching(expression(e.args.last()), e.member.takeIf { it.isNotEmpty() }?.let(::name)).group()
        OR_THROW -> arg().catching(flow.fault(ThrowableTypes.state)).group()
        ERROR_NAME -> invoke("@errorName", arg())
        STRUCT -> ordered(e.args) { values ->
            val decl = requireNotNull((e.type as ZigNative).declaration)
            record(ty(e.type), decl.fields.zip(values) { field, value -> name(field.name) to value })
        }
        FIELD -> arg().group().dot(name(e.member))
        SET_FIELD -> store(arg().group().dot(name(e.member)))
        ENUM -> if ((e.type as ZigNative).declaration?.nativeKind == ZigNominal.ERROR)
            cast(ty(e.type), err(name(e.member))) else ty(e.type).dot(name(e.member))
        UNION -> record(ty(e.type), listOf(name(e.member) to if (e.args.isEmpty()) UnitLiteral else arg()))
        UNION_IS, UNION_READ, UNION_UNSAFE -> ordered(e.args, true) { (v) ->
            val decl = requireNotNull((e.args.first().type as ZigNative).declaration)
            val field = name(e.member)
            if (e.op == UNION_UNSAFE || decl.fields.size == 1 && e.op == UNION_READ) v.dot(field)
            else {
                val payload = temp()
                val inspect = e.op == UNION_IS
                val cases = buildList {
                    add(arm(tag(field), if (inspect) bool(true) else id(payload), if (inspect) null else payload))
                    if (decl.fields.size > 1) add(arm(null, if (inspect) bool(false) else flow.fault(ThrowableTypes.state)))
                }
                Switch(v, cases).group()
            }
        }
        CLOSURE -> persistentClosure(e)
        RETAIN -> io(arg().group().call("retain"))
        RELEASE -> arg().group().call("release").catching(flow.fault(ThrowableTypes.state)).group()
        CALLBACK -> {
            val fn = program.bySymbol.getValue(e.member)
            val adapter = fn.captures.isNotEmpty() && e.member in program.throwing
            val target = id(if (adapter) callbackName(e.member) else name(e.member))
            if (fn.cLambda) invoke("kzt_CClosure", target).dot("invoke").addr() else target.addr()
        }
        INVOKE -> ordered(e.args, true) { values ->
            if (e.args.first().type.zigClosure()) io(values.first().call("call", tuple(values.drop(1))))
            else scopedCallbacks(e.args.take(1), Invoke(values.first(), values.drop(1)), e.location)
        }
        BORROW, BORROW_SLICE -> error("a Zig borrow must be prepared by its direct caller")
    }
}

private fun AstBody.persistentClosure(e: Projected): Z {
    val label = temp()
    val access = temp()
    val plan = if (e.args.any { it.type.tracked() }) temp() else null
    val env = temp()
    val stress = bool(program.profile.gcStress)
    return ZBlock(buildList {
        add(varZ(access, record(id("kzt_Managed").dot("Scope"), emptyList())))
        add(id(access).call("enter", stress))
        add(defer(id(access).call("leave")))
        if (plan != null) {
            add(varZ(plan, fields("destination" to id(access).call("allocator"), "scratch" to invoke("kzt_backing"),
                "reuse_shared" to bool(true)), id("kzt_Snapshot")))
            add(defer(id(plan).call("deinit")))
        }
        val members = e.args.mapIndexed { i, ref ->
            val value = expression(ref)
            val capture = when {
                (ref as Read).slot.closureCell -> value.group().addr()
                ref.type.tracked() -> flow.allocate(invoke(program.snapshotName(ref.type), id(requireNotNull(plan)).addr(), value))
                else -> value
            }
            "p$i" to capture
        }
        add(letZ(env, record(id(environment(e.member)), members)))
        if (plan != null) add(flow.allocate(id(plan).call("finish")))
        val make = ty(e.type).call("create", id(env), id(name(e.member)),
            bool(e.member in program.allocatorArguments), bool(e.member in program.throwing), stress)
        add(leave(label, io(make)))
    }, label)
}

internal fun callbackName(symbol: String) = "kzt_enter_$symbol"
internal fun environment(symbol: String) = "kzt_Env_$symbol"
internal fun closure(symbol: String) = invoke("kzt_Closure", id(environment(symbol)))

internal fun AstBody.nativeCall(e: Call, fn: PhysicalFunction): Z {
    val zig = requireNotNull(fn.zigImport)
    val staged = e.arguments.map {
        if (it is Projected && it.op in setOf(BORROW, BORROW_SLICE)) it.args.single() else it
    }
    return ordered(staged, true) { values ->
        val raw = values.mapIndexed { i, v ->
            val arg = e.arguments[i] as? Projected
            when (arg?.op) {
                BORROW -> v.call("ptr", ty((arg.type as ZigNative).element))
                BORROW_SLICE -> {
                    val t = (arg.type as ZigNative).element
                    id("kzt_Zig").call("slice", ty(t), sequencePointer(arg.args.single().type, v))
                }
                else -> v
            }
        }.toMutableList()
        for ((position, index) in zig.typeArguments) raw.add(position, ty(fn.genericArguments[index]))
        val call = Invoke(invoke("@import", string(zig.file)).dot(name(zig.member)), raw)
        val foreign = if (!program.sharedGc) call else {
            val paused = temp()
            val label = temp()
            ZBlock(listOf(letZ(paused, id("kzt_Pause").call("begin", bool(false))),
                defer(id(paused).call("end")), leave(label, call)), label)
        }
        scopedCallbacks(e.arguments, foreign, e.location)
    }
}

private fun AstBody.scopedCallbacks(arguments: List<Expression>, call: Z, location: org.kzig.core.SourceSpan): Z {
    val callbacks = arguments.filterIsInstance<Projected>()
        .filter { it.op == CALLBACK && it.args.isNotEmpty() }.distinctBy { it.member }
    if (callbacks.isEmpty()) return call
    val label = temp()
    return ZBlock(buildList {
        val failure = if (callbacks.any { it.member in program.throwing }) temp() else null
        if (failure != null) {
            add(varZ(failure, id("kzt_MaybeThrowable").dot("none")))
            addAll(protect(failure))
        }
        for (callback in callbacks) {
            val context = temp()
            val previous = temp()
            val env = closure(callback.member)
            val fields = buildList {
                callback.args.forEachIndexed { i, ref -> add("p$i" to expression(ref).group().addr()) }
                if (callback.member in program.throwing) add("failure" to id(requireNotNull(failure)).addr())
                if (callback.member in program.allocatorArguments) add("allocator" to allocator)
            }
            add(letZ(context, record(id(environment(callback.member)), fields)))
            add(letZ(previous, env.call("push", id(context).addr())))
            add(defer(env.call("pop", id(previous))))
        }
        if (failure == null) add(leave(label, call)) else {
            val result = temp()
            add(letZ(result, call))
            add(ZIf(id(failure).dot("has"), flow.fail(flow.note(id(failure).dot("payload"), location, false))))
            add(leave(label, id(result)))
        }
    }, label)
}
