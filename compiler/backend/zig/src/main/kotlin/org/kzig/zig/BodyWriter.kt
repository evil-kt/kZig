package org.kzig.zig

import org.kzig.core.SourceSpan
import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

internal fun AstBody.readLocation(location: FieldLocation): Z {
    fun read(base: Z) = readPath(location.owner, base, location.path)
    location.alias?.let { return read(id(name(it.name))) }
    fun unpack(raw: Z) = read(if (location.owner.identity) invoke("kzt_data", id(name(location.owner.name)), raw) else raw.group())
    if (!location.physical.projected) return unpack(expression(location.root))
    return ordered(listOf(location.root), true) { unpack(it.single()) }
}

internal fun AstBody.container(location: FieldLocation, use: (Z, Z?) -> Z): Z {
    location.alias?.let { return use(id(name(it.name)), null) }
    if (location.owner.identity)
        return use(invoke("kzt_data", id(name(location.owner.name)), expression(location.root)), null)
    return atLocation(location.root, use = use)
}

internal fun AstBody.writeTo(target: Expression, value: Expression): Z {
    val addr = temp()
    val label = temp()
    return atLocation(target, replacing = target is Deref) { pointer, _ ->
        ZBlock(listOf(letZ(addr, pointer)) + protect(addr) + id(addr).deref().assign(expression(value)) + leave(label), label)
    }.group()
}

/** Snapshot the entire RHS before any write, including overlapping projections. */
internal fun AstBody.scatter(location: FieldLocation, value: Expression): Z {
    val physical = location.physical
    val target = location.path.last().type as RecordType
    return container(location) { ptr, _ ->
        val dest = temp()
        val input = temp()
        val label = temp()
        val root = memberPath(id(dest), physical.fields)
        ZBlock(buildList {
            add(letZ(dest, ptr))
            addAll(protect(dest))
            add(letZ(input, expression(value)))
            for (leaf in physical.host.layout.physical) {
                if (leaf.path.take(physical.prefix.size) != physical.prefix) continue
                add(root.dot(name(leaf.name)).assign(readPath(target, id(input), leaf.path.drop(physical.prefix.size))))
            }
            add(leave(label))
        }, label)
    }.group()
}

internal fun AstBody.borrow(value: Address): Z {
    val source = value.storage
    if (source is Deref) return expression(source.reference)
    return atLocation(source) { ptr, owner ->
        when {
            owner != null -> flow.allocate(id("kzt_Ref").call("init", allocator, ptr, owner.call("domain"), owner.call("addressOf")))
            value.direct && value.storage.rootSlot()?.promoted != true -> id("kzt_Ref").call("direct", ptr)
            else -> flow.allocate(invoke("kzt_borrow", allocator, ptr))
        }
    }
}

internal fun seqType(t: SequenceType) = invoke("kzt_Seq", ty(t.element))
internal fun sequencePointer(type: KType, handle: Z) = handle.group().call("ptr", seqType(type as SequenceType))

/** An interior borrow must retain its sequence handle even if the final
 * pointer is naturally aligned. */
internal fun AstBody.atLocation(value: Expression, replacing: Boolean = false, use: (Z, Z?) -> Z): Z = when (value) {
    is Deref -> use(pointer(value.reference, replacing), null)
    is GetField -> {
        val location = requireNotNull(value.fieldLocation(projectedReceiver))
        val physical = location.physical
        check(!physical.projected) { "no address for an inline projection" }
        container(location) { base, owner -> use(memberPath(base.group(),physical.fields).group().addr(), owner) }
    }
    is SequenceCall if value.op == SequenceOp.GET -> ordered(value.args, true) { (array, index) ->
        val receiver = sequencePointer(value.args.first().type, array)
        use(checkedIndex(receiver, index, receiver.call("slot", index), value.boundsFailure), array)
    }
    else -> use(expression(value).group().addr(), null)
}

internal fun AstBody.pointer(ref: Expression, replacing: Boolean = false): Z {
    val target = ty((ref.type as RefType).value)
    val code = expression(ref)
    if (program.sharedGc && ref.requiresRootCheck()) {
        val label = temp()
        val r = temp()
        val token = id(r).call("token")
        val rooted = token.ne(num(0))
        val invalid = if (replacing) rooted else rooted.op("and", id("kzt_world").call("valid", invoke("@bitCast", token)).not())
        return ZBlock(listOf(letZ(r, code), ZIf(invalid, flow.fault(ThrowableTypes.state)), leave(label, id(r).call("ptr", target))), label)
    }
    return if (ref.isDirectBorrow()) cast(ZPtr(target), invoke("@ptrFromInt", code.group().dot("bits")))
        else code.group().call("ptr", target)
}

internal fun AstBody.directCall(e: Call): Z {
    val target = program.bySymbol.getValue(e.symbol)
    target.zigImport?.let { zig ->
        if (zig.projected) return nativeCall(e, target)
        if (zig.hasStorage || zig.fallible || zig.typeCount > 0 || zig.parameters.any { it.comptime } ||
            target.result is RecordType || target.parameters.any { it.type is RecordType })
            return zigCall(e, target, zig)
    }
    if (target.member && target.parameters.first().written) {
        val self = temp()
        val label = temp()
        val receiver = e.arguments.first()
        val loc = receiver.fieldLocation(projectedReceiver)?.takeIf { it.physical.projected }
        val view = loc?.let { ProjectedMethod(e.symbol, it.owner, it.path) }
        val args = ordered(e.arguments.drop(1)) { rest -> call(e.symbol, listOf(id(self)) + rest, e.location, view) }
        val invoke = { ptr: Z, _: Z? ->
            ZBlock(listOf(letZ(self, ptr)) + protect(self) + leave(label, args), label)
        }
        return if (loc != null) container(loc, invoke) else atLocation(receiver, use = invoke)
    }
    val stage = target.linkage.imported &&
        (program.sharedGc && !target.isolated || target.parameters.any { it.cBuffer })
    return ordered(e.arguments, stage && e.arguments.isNotEmpty()) { call(e.symbol, it, e.location, logical = e.logical) }
}

internal fun AstBody.call(symbol: String, args: List<Z>, site: SourceSpan, view: ProjectedMethod? = null,
                          logical: LogicalFunction? = null): Z {
    val target = program.bySymbol.getValue(symbol)
    val boundary = logical?.takeIf { it.symbol != symbol }
    fun convert(raw: Z, from: KType, to: KType) =
        if (ty(from) == ty(to)) raw else invoke("kzt_repack", ty(to), raw)
    val fallible = symbol in program.throwing
    val context = if (symbol in program.allocatorArguments && (target.linkage == Linkage.INTERNAL || fallible))
        listOf(allocator) else emptyList()
    val callee = if (view != null) program.projectedMethods.getValue(view)
        else if (fallible && target.linkage == Linkage.EXPORT) "kzt_body_$symbol" else symbol
    val setup = mutableListOf<Z>()
    val values = if (boundary != null) args.mapIndexed { i, value ->
        convert(value, boundary.parameters[i].type, target.parameters[i].type)
    } else if (target.linkage != Linkage.EXTERNAL) args else args.flatMapIndexed { i, value ->
        val slot = target.parameters[i]
        val ref = slot.type as? RefType
        when {
            slot.cBuffer -> {
                val buffer = temp()
                val length = temp()
                val data = temp()
                setup += letZ(buffer, sequencePointer(slot.type, value))
                setup += letZ(length, id(buffer).call("size"))
                setup += letZ(data, ZIf(id(length).eq(num(0)), id("null"), id(buffer).dot("items").dot("ptr")), abiType(slot))
                listOf(id(data), id(length))
            }
            ref != null -> listOf(value.group().call("raw", ty(ref.value)))
            else -> listOf(value)
        }
    }
    val code = target.zigImport?.let { zig ->
        Invoke(invoke("@import", string(zig.file)).dot(name(zig.member)), values)
    } ?: Invoke(name(callee), context + values)
    if (program.sharedGc && target.linkage.imported && !target.isolated) {
        val paused = temp()
        setup += letZ(paused, id("kzt_Pause").call("begin", bool(false)))
        setup += defer(id(paused).call("end"))
    }
    if (setup.isNotEmpty()) {
        val label = temp()
        return ZBlock(setup + leave(label, code), label)
    }
    val result = if (fallible) flow.call(code, target.result == Scalar.NEVER, site) else code
    return if (boundary != null) convert(result, target.result, boundary.result) else result
}

internal fun AstBody.construct(record: RecordType, args: List<Z>, stack: Boolean = false): Z {
    val type = id(name(record.name))
    val value = record(type, physicalFields(record, args))
    return if (record.identity && !stack) flow.allocate(invoke("kzt_object", type, allocator, value)) else value
}

internal fun AstBody.copyValue(e: Copy): Z {
    val label = temp()
    val src = temp()
    val lines = mutableListOf<Z>()
    if (e.values.any { it == null }) {
        lines += letZ(src, expression(e.receiver))
        lines += protect(src, e.receiver.type)
    } else lines += id("_").assign(cast(ty(e.receiver.type), expression(e.receiver)))
    val supplied = e.values.map { value ->
        value?.let {
            val local = temp()
            lines += letZ(local, expression(value))
            lines += protect(local, value.type)
            id(local)
        }
    }
    val args = e.type.fields.mapIndexed { i, field -> supplied[i] ?: fieldAccess(e.type, id(src), field) }
    return ZBlock(lines + leave(label, construct(e.type, args)), label)
}
