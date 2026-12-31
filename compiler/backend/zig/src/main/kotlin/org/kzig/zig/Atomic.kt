package org.kzig.zig

import org.kzig.ir.*

internal fun AstBody.parallel(e: ParallelInt) = ordered(listOf(e.count) + e.captures, true) { args ->
    val call = invoke("kzt_parallel", id(name(e.symbol)), allocator, args.first(), tuple(args.drop(1)),
        bool(program.profile.gcStress), num(program.tag(e.type)))
    flow.call(call, site = e.location)
}

internal fun AstBody.synchronizedBlock(e: Synchronized): Z {
    val owner = id(name((e.lock.type as RecordType).name))
    val ref = temp()
    val guard = temp()
    val label = temp()
    val lines = listOf(letZ(ref, expression(e.lock))) + protect(ref) + listOf(
        id("kzt_Guard").undefinedVar(guard), id(guard).call("enter", owner, id(ref)), defer(id(guard).call("leave")))
    val result = expression(e.body)
    return if (e.body.type == Scalar.NEVER) ZBlock(lines + terminal(e.body, result)).group()
        else ZBlock(lines + leave(label, result), label)
}

/** All accesses use the same sequentially consistent order. */
internal fun AstBody.atomic(e: AtomicAccess, args: List<Z>): Z {
    val owner = id(name((e.receiver.type as RecordType).name))
    val pointer = invoke("kzt_data", owner, args.first()).dot("word").addr()
    val type = ty(e.kind.scalar)
    val order = tag("seq_cst")
    fun rmw(op: String) = invoke("@atomicRmw", type, pointer, tag(op), args[1], order)
    fun compare() = invoke("@cmpxchgStrong", type, pointer, args[1], args[2], order, order)
    return when (e.op) {
        AtomicOp.LOAD -> invoke("@atomicLoad", type, pointer, order)
        AtomicOp.STORE -> invoke("@atomicStore", type, pointer, args[1], order)
        AtomicOp.EXCHANGE -> rmw("Xchg")
        AtomicOp.COMPARE_SET -> compare().eq(id("null")).group()
        AtomicOp.COMPARE_EXCHANGE -> compare().op("orelse", args[1]).group()
        AtomicOp.FETCH_ADD -> rmw("Add")
        AtomicOp.ADD_FETCH -> rmw("Add").op("+%", args[1]).group()
        AtomicOp.PLUS_ASSIGN, AtomicOp.MINUS_ASSIGN -> {
            val label = temp()
            val update = rmw(if (e.op == AtomicOp.PLUS_ASSIGN) "Add" else "Sub")
            ZBlock(listOf(id("_").assign(update), leave(label)), label)
        }
    }
}
