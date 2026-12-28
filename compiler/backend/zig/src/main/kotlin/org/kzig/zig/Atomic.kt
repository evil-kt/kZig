package org.kzig.zig

import org.kzig.ir.*

/** Use one total order for the initial API. The object access path acquires
 * a shared lease before any atomic instruction can touch a shared payload. */
internal fun emitAtomic(e: AtomicAccess, args: List<String>, temp: () -> String): String {
    val owner = e.receiver.type as RecordType
    val pointer = "&(${args.first()}).ptr(${name(owner.name)}).word"
    val location = "${type(e.kind.scalar)}, $pointer"
    fun rmw(operation: String) = "@atomicRmw($location, .$operation, ${args[1]}, .seq_cst)"
    fun compare() = "@cmpxchgStrong($location, ${args[1]}, ${args[2]}, .seq_cst, .seq_cst)"
    return when (e.op) {
        AtomicOp.LOAD -> "@atomicLoad($location, .seq_cst)"
        AtomicOp.STORE -> "@atomicStore($location, ${args[1]}, .seq_cst)"
        AtomicOp.EXCHANGE -> rmw("Xchg")
        AtomicOp.COMPARE_SET -> "(${compare()} == null)"
        AtomicOp.COMPARE_EXCHANGE -> "(${compare()} orelse ${args[1]})"
        AtomicOp.FETCH_ADD -> rmw("Add")
        AtomicOp.ADD_FETCH -> "(${rmw("Add")} +% ${args[1]})"
        AtomicOp.PLUS_ASSIGN, AtomicOp.MINUS_ASSIGN -> {
            val label = temp()
            val update = rmw(if (e.op == AtomicOp.PLUS_ASSIGN) "Add" else "Sub")
            "$label: { _ = $update; break :$label; }"
        }
    }
}
