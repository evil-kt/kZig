package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

internal fun AstBody.localGc(e: LocalGc): Z {
    val heap = id("kzt_current").present()
    val value = when (e.op) {
        GcOp.COLLECT -> heap.call("collect", fields().addr())
        GcOp.LIVE -> heap.dot("stats").dot("live")
        GcOp.COLLECTIONS -> heap.dot("stats").dot("collections")
    }
    return cast("i32", invoke("@intCast", value))
}

internal fun AstBody.shared(e: Shared): Z {
    val arg = e.argument?.let(::expression)
    fun input() = requireNotNull(arg)
    fun typeId() = num(program.tag(requireNotNull(e.subject)))
    return when (e.op) {
        SharedOp.WEAK -> io(invoke("kzt_make_weak", input()))
        SharedOp.OPEN_WEAK -> io(invoke("kzt_open_weak", input(), typeId()))
        SharedOp.RELEASE_WEAK -> invoke("kzt_release_weak", input())
        SharedOp.ROOT -> io(invoke("kzt_register_root", input()))
        SharedOp.OPEN -> io(invoke("kzt_open_root", input(), typeId()))
        SharedOp.TOKEN -> cast("i64", invoke("@bitCast", input().group().call("token")))
        SharedOp.RELEASE -> invoke("kzt_release_root", input())
        SharedOp.COLLECT -> flow.allocate(invoke("kzt_shared_collect"))
        SharedOp.LIVE -> invoke("kzt_shared_live")
    }
}

internal fun AstBody.manual(e: Manual): Z {
    val input = expression(e.argument)
    val ref = (if (e.op == ManualOp.FREE) e.argument.type else e.type) as RefType
    val obj = (ref.value as? RecordType)?.takeIf { it.identity }
    val subject = obj?.let { id(name(it.name)) } ?: ty(ref.value)
    return when (e.op) {
        ManualOp.ALLOC -> flow.allocate(invoke(if (obj == null) "kzt_manualAlloc" else "kzt_manualObject", subject, input))
        ManualOp.FREE -> invoke(if (obj == null) "kzt_manualFree" else "kzt_manualObjectFree", subject, input)
        ManualOp.ATTACH -> invoke("kzt_attach", subject, allocator, input).catching(flow.fault(ThrowableTypes.argument)).group()
    }
}

internal fun AstBody.region(e: Region): Z {
    val terminal = e.body.type == Scalar.NEVER
    fun finish(label: String, lines: List<Z>, result: Z): Z =
        if (terminal) ZBlock(lines + terminal(e.body, result)).group() else ZBlock(lines + leave(label, result), label)
    when (e.kind) {
        RegionKind.LOCAL -> return inScope(if (program.localGc) id("kzt_current").present().call("allocator") else id("kzt_ctx"), e.body)
        RegionKind.GLOBAL -> {
            val label = temp()
            val body = inScope(id("kzt_world").dot("heap").call("allocator"), e.body)
            val thread = id("kzt_thread").present()
            return finish(label, listOf(thread.call("enter").catching(invoke("@trap")), defer(thread.call("leave"))), body)
        }
        RegionKind.MANUAL -> return inScope(invoke("kzt_manualAllocator"), e.body)
        else -> Unit
    }
    val label = temp()
    val pool = temp()
    val inner = temp()
    val snapshot = e.snapshot
    val computation = inScope(id(inner), e.body, snapshot?.binding?.type?.tracked() == true)
    val strict = e.kind == RegionKind.STRICT
    val lines = mutableListOf<Z>()
    fun buffer(expr: Expression) = invoke("kzt_buffer", expression(expr), num(e.capacity)).catching(flow.fault(ThrowableTypes.argument))
    fun trace(event: Int) = invoke("kzt_trace", num(event))
    if (uses(id(inner))) {
        val heap = id("kzt_std").dot("heap")
        if (strict) {
            val bytes = temp()
            val outside = e.buffer
            val data = if (outside == null) {
                lines += Binding(true, bytes, ArrayType(num(e.capacity), id("u8")), id("undefined"), num(16))
                id(bytes).addr()
            } else {
                lines += letZ(bytes, buffer(outside))
                id(bytes)
            }
            lines += varZ(pool, heap.dot("FixedBufferAllocator").call("init", data))
        } else lines += varZ(pool, heap.dot("ArenaAllocator").call("init", invoke("kzt_backing")))
        lines += letZ(inner, id(pool).call("allocator"))
    } else e.buffer?.let { lines += id("_").assign(buffer(it)) }
    lines += trace(1)
    lines += defer(trace(2))
    if (!strict && uses(id(inner))) lines += defer(id(pool).call("deinit"))
    if (snapshot != null) {
        val slot = snapshot.binding
        val repr = ty(slot.type)
        val raw = expression(snapshot.source)
        val copy = if (slot.type.tracked())
            flow.allocate(id("kzt_Snapshot").call("copy", repr, raw, id(inner), id(program.snapshotName(slot.type))))
        else raw
        lines += if (slot.read) letZ(name(slot.name), copy, repr) else id("_").assign(cast(repr, copy))
    }
    val calculated = if (strict) {
        val isolated = temp()
        val prologue = buildList {
            if (program.sharedGc) {
                val saved = temp()
                add(letZ(saved, id("kzt_Pause").call("begin", bool(true))))
                add(defer(id(saved).call("end")))
            }
            add(trace(3))
            add(defer(trace(4)))
        }
        finish(isolated, prologue, computation)
    } else computation
    val input = e.result
    val callback = e.complete
    if (terminal || input == null || callback == null) {
        if (terminal && strict) return ZBlock(lines + calculated).group()
        return finish(label, lines, calculated)
    }
    if (input.read) {
        lines += letZ(name(input.name), calculated)
        lines += protect(name(input.name), input.type)
    } else lines += id("_").assign(cast(ty(input.type), calculated))
    lines += trace(7)
    return ZBlock(lines + leave(label, expression(callback)), label)
}
