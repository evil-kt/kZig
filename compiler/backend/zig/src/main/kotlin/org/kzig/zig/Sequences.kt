package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

internal fun AstBody.listView(e: ListView) = ordered(listOf(e.original), true) { (owner) ->
    val item = (e.original.type as SequenceType).element
    val payload = (item as? OptionalType)?.payload ?: item
    flow.allocate(invoke("kzt_list_view", ty(item), bool(payload.byReference), num(program.tag(payload)),
        num(program.tag(e.type)), allocator, owner))
}

internal fun AstBody.newSequence(e: NewSequence): Z {
    val seq = temp()
    val label = temp()
    val filled = e.type.kind == SequenceKind.ARRAY || e.elements != null || e.initializer != null
    val failure = temp()
    val invalid = if (e.type.kind == SequenceKind.ARRAY) ThrowableTypes.negativeSize else ThrowableTypes.argument
    val init = seqType(e.type).call("init", allocator, expression(e.size), num(program.tag(e.type))).catching(
        ZIf(id(failure).eq(err("NegativeLength")), flow.fault(invalid), flow.fault(ThrowableTypes.memory)), failure).group()
    if (!filled) return invoke("kzt_sequence_handle", init)
    val values = e.elements
    val items = id(seq).dot("items")
    val length = id(seq).dot("meta").dot("len")
    return ZBlock(buildList {
        add(letZ(seq, init))
        addAll(protect(seq))
        if (values != null) {
            values.forEachIndexed { index, value ->
                add(items.at(num(index)).assign(expression(value)))
                add(length.op("+=", num(1)))
            }
        } else if (e.initializer != null) {
            val dest = temp()
            val index = temp()
            val slot = e.index
            val setup = if (slot?.read == true) indexValue(slot, id(index)) else emptyList()
            val fill = id(dest).deref().assign(expression(requireNotNull(e.initializer)))
            add(ForEach(items, "*$dest", ZBlock(setup + fill + length.op("+=", num(1))), index.takeIf { slot?.read == true }))
        } else {
            add(invoke("@memset", items, if (e.type.element == Scalar.BOOL) bool(false) else num(0)))
            add(length.assign(invoke("@intCast", items.dot("len"))))
        }
        add(leave(label, invoke("kzt_sequence_handle", id(seq))))
    }, label)
}

internal fun AstBody.checkedIndex(receiver: Z, index: Z, access: Z, failure: ExceptionType = ThrowableTypes.arrayBounds): Z =
    ZIf(index.op("<", num(0)).op("or", index.op(">=", receiver.call("size"))), flow.fault(failure), access).group()

internal fun AstBody.sequenceCall(e: SequenceCall): Z = ordered(e.args,
    managed && e.op in setOf(SequenceOp.REVERSE, SequenceOp.COPY, SequenceOp.ADD)) { args ->
    val receiver = sequencePointer(e.args.first().type, args.first())
    val params = args.drop(1)
    fun op(method: String) = Invoke(receiver.dot(method), params)
    when (e.op) {
        SequenceOp.GET -> {
            val get = if ((e.args.first().type as SequenceType).projectsElements)
                flow.allocate(Invoke(receiver.dot("projectedGet"), params + allocator)) else op("get")
            transfer(e.type, checkedIndex(receiver, args[1], get, e.boundsFailure))
        }
        SequenceOp.SET -> checkedIndex(receiver, args[1], op("set"))
        SequenceOp.REPLACE -> checkedIndex(receiver, args[1], op("replace"))
        SequenceOp.ADD -> flow.allocate(op("add"))
        SequenceOp.SIZE -> op("size")
        SequenceOp.REVERSE, SequenceOp.COPY -> {
            val method = if (e.op == SequenceOp.REVERSE) "reverse" else "duplicate"
            invoke("kzt_sequence_handle", flow.allocate(receiver.call(method, allocator, num(program.tag(e.type)))))
        }
        SequenceOp.STRIDE -> {
            val label = temp()
            val size = invoke("@sizeOf", invoke("@TypeOf", receiver.dot("items").at(num(0))))
            ZBlock(listOf(id("_").assign(receiver.call("size")), leave(label, cast("i32", size))), label)
        }
    }
}
