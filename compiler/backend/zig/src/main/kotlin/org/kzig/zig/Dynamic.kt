package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

internal fun Program.tag(target: KType): Int =
    typeIds[if (target is ExceptionType) ThrowableTypes.throwable else target] ?: error("missing runtime type ID for $target")
internal fun Program.typeTable(): List<Z> = buildList {
    val values = mutableListOf<Z>(fields("id" to num(0), "kind" to tag("none")))
    for ((t, index) in typeIds) {
        val row = mutableListOf<Pair<String,Z>>("id" to num(index))
        if (t is RecordType) {
            row += "kind" to tag(if (t.identity) "class" else "value")
            row += "size" to num(t.layout.size)
            row += "alignment" to num(t.layout.alignment)
            if (t.identity) row += "payload_offset" to num(objectLayout(t).payloadOffset)
            if (t.layout.scan.isNotEmpty()) row += "scan" to id(name("kzt_scan_${t.name}")).addr()
            if (t.interfaces.isNotEmpty())
                row += "interfaces" to tuple(t.interfaces.map { interfaceIds.getValue(it) }.sorted().map(::num)).addr()
        } else {
            val repr = if (t is SequenceType) seqType(t) else ty(t)
            row += "kind" to tag(if (t is SequenceType) "sequence" else "value")
            row += "size" to invoke("@sizeOf", repr)
            row += "alignment" to invoke("@alignOf", repr)
        }
        values += record(null, row)
    }
    add(letZ("kzt_type_table", arrayOfZ(id("kzt_TypeInfo"), values).copy(multiline = true)))
    if (usesDynamic) {
        val target = id("target")
        add(ZFn("", "kzt_implements", listOf("id" to id("u32"), "target" to id("u32")), id("bool"),
            block(ZIf(target.eq(num(0)), ret(bool(false))),
                ForEach(id("kzt_type_table").at(id("id")).dot("interfaces"), "implemented",
                    ZIf(target.eq(id("implemented")), ret(bool(true)))), ret(bool(false))), comptime = setOf(1)))
    }
}

internal fun Program.unpack(target: KType, value: Z): Z =
    if (target.byReference) value.group().dot("ref") else invoke("kzt_cast", ZPtr(ty(target)), value, num(tag(target))).deref()

private fun SequenceType.accepts(actual: SequenceType) = element == actual.element && when (kind) {
    SequenceKind.LIST -> actual.kind != SequenceKind.ARRAY
    SequenceKind.MUTABLE_LIST -> actual.kind == SequenceKind.MUTABLE_LIST || actual.kind == SequenceKind.ARRAY_LIST
    else -> kind == actual.kind
}

private fun AstBody.dynamicTest(target: KType, value: Z): Z = with(program) {
    if (target == ANY) return value.group().dot("ref").dot("bits").ne(num(0)).group()
    val typeId = value.group().call("typeId")
    if (target is DynamicType) return invoke("kzt_implements", typeId, num(interfaceIds[target] ?: 0))
    if (target is SequenceType && target.kind != SequenceKind.ARRAY) {
        val tags = sequenceTypes.filter { target.accepts(it) }.map { num(tag(it)) }
        if (tags.size > 1) return Switch(typeId, listOf(Case(tags, null, bool(true)), arm(null, bool(false)))).group()
    }
    val correctBox = typeId.eq(num(tag(target))).group()
    if (target !is ExceptionType || target == ThrowableTypes.throwable) return correctBox
    return correctBox.op("and", flow.matches(unpack(target, value).group().dot("code"), target)).group()
}

internal fun Program.dynamicHelpers(): List<Z> = buildList {
    val params = listOf("a" to id("kzt_Dyn"), "b" to id("kzt_Dyn"))
    val a = id("a")
    val b = id("b")
    val left = a.dot("ref").dot("bits")
    val right = b.dot("ref").dot("bits")
    val same = ZIf(left.eq(right), ret(bool(true)))
    val absent = ZIf(left.eq(num(0)).op("or", right.eq(num(0))), ret(bool(false)))
    val identities = dynamicTypes.filter { it is RecordType && it.enumeration || it is ExceptionType }.map { num(tag(it)) }
    add(ZFn("", "kzt_identical", params, id("bool"), ZBlock(buildList {
        add(same)
        if (identities.isEmpty()) add(ret(bool(false))) else {
            add(absent)
            add(ret(Switch(a.call("typeId"), listOf(Case(identities, null, invoke("kzt_equal", a, b)), arm(null, bool(false))))))
        }
    })))
    val equal = dynamicTypes.map { t -> arm(num(tag(t)), equality(t, unpack(t, a), unpack(t, b), false)) }
    add(ZFn("", "kzt_equal", params, id("bool"), block(same, absent, letZ("id", a.call("typeId")),
        ZIf(id("id").ne(b.call("typeId")), ret(bool(false))),
        ret(Switch(id("id"), equal + arm(null, bool(false)), true)))))
    val item = id("item")
    val hashes = dynamicTypes.map { t -> arm(num(tag(t)), hashCodeOf(t, unpack(t, item))) }
    add(ZFn("", "kzt_dynamic_hash", listOf("item" to id("kzt_Dyn")), id("i32"),
        block(ret(Switch(item.call("typeId"), listOf(arm(num(0), num(0))) + hashes + arm(null, id("unreachable")), true)))))
}

internal fun AstBody.requirePresent(e: RequirePresent): Z {
    if (!e.checked && e.value.type is OptionalType) return expression(e.value).group().dot("payload")
    return ordered(listOf(e.value), true) { (v) ->
        val failure = flow.fault(ThrowableTypes.nullPointer)
        if (e.value.type is OptionalType) ZIf(v.dot("has"), v.dot("payload"), failure).group()
        else {
            val ref = if (e.value.type is DynamicType) v.dot("ref") else v
            ZIf(ref.dot("bits").eq(num(0)), failure, v).group()
        }
    }
}

internal fun AstBody.pack(e: Pack): Z {
    val concrete = e.value.type
    val raw = expression(e.value)
    val dyn = id("kzt_Dyn")
    return if (concrete.byReference) dyn.call("reference", raw)
        else flow.allocate(dyn.call("boxed", ty(concrete), allocator, raw, num(program.tag(concrete))))
}

internal fun AstBody.unpack(e: Unpack): Z {
    if (e.provenReference) return expression(e.value).group().dot("ref")
    val failureType = e.target as? ExceptionType
    if (failureType != null && e.value.type !is DynamicType) return ordered(listOf(e.value), true) { (input) ->
        val nullable = e.value.type is OptionalType
        val failure = if (nullable) input.dot("payload") else input
        val none = ty(e.type).dot("none")
        val matched = if (e.type is OptionalType) ty(e.type).call("some", failure) else failure
        val mismatch = if (e.mode == CastMode.SAFE) none else flow.fault(ThrowableTypes.cast)
        val checked = ZIf(flow.matches(failure.dot("code"), failureType), matched, mismatch).group()
        if (nullable) ZIf(input.dot("has"), checked,
            if (e.mode == CastMode.REQUIRED) flow.fault(ThrowableTypes.nullPointer) else none).group() else checked
    }
    return ordered(listOf(e.value), true) { (obj) ->
        val target = e.target
        val selected = if (target is DynamicType) obj else program.unpack(target, obj)
        val raw = transfer(target, selected)
        val cast = if (e.type is OptionalType) ty(e.type).call("some", raw) else raw
        val none = ty(e.type).dot("none")
        val empty = obj.dot("ref").dot("bits").eq(num(0))
        val failure = when (e.mode) {
            CastMode.SAFE -> none
            CastMode.NULLABLE -> ZIf(empty, none, flow.fault(ThrowableTypes.cast)).group()
            CastMode.REQUIRED -> ZIf(empty, flow.fault(ThrowableTypes.nullPointer), flow.fault(ThrowableTypes.cast)).group()
        }
        ZIf(dynamicTest(target, obj), cast, failure).group()
    }
}

internal fun AstBody.typeTest(e: TypeTest): Z {
    val source = e.value.type
    if ((source is ExceptionType || source is OptionalType && source.payload is ExceptionType) && e.target is ExceptionType)
        return ordered(listOf(e.value), true) { (obj) ->
            val failure = if (source is OptionalType) obj.dot("payload") else obj
            val match = flow.matches(failure.dot("code"), e.target as ExceptionType)
            if (source is OptionalType) ZIf(obj.dot("has"), match, bool(e.acceptsNull)).group() else match
        }
    if (source is DynamicType) return ordered(listOf(e.value), true) { (obj) ->
        val test = dynamicTest(e.target, obj)
        if (e.acceptsNull) obj.dot("ref").dot("bits").eq(num(0)).op("or", test).group() else test
    }
    val actual = (source as? OptionalType)?.payload ?: source
    val result = bool(e.target == ANY || e.target == actual || (actual is RecordType && e.target in actual.interfaces))
    val label = temp()
    val arg = expression(e.value)
    return when {
        source is OptionalType -> ZIf(arg.group().dot("has"), result, bool(e.acceptsNull)).group()
        source is RefType || source is RecordType && source.identity ->
            ZIf(arg.group().dot("bits").ne(num(0)), result, bool(e.acceptsNull)).group()
        else -> ZBlock(listOf(id("_").assign(cast(ty(source), arg)), leave(label, result)), label)
    }
}

internal fun AstBody.virtualCall(e: VirtualCall) = ordered(e.args, true) { args ->
    val obj = args.first()
    val arms = e.targets.map { (target, symbol) ->
        val impl = program.bySymbol.getValue(symbol)
        val self = if (!target.identity && impl.parameters.first().written)
            invoke("kzt_cast", ZPtr(ty(target)), obj, num(program.tag(target))) else program.unpack(target, obj)
        arm(num(program.tag(target)), call(symbol, listOf(self) + args.drop(1), e.location))
    }
    Switch(obj.call("typeId"), arms + arm(null, invoke("@trap")), true)
}
