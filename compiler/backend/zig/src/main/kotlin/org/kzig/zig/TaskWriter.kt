package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

private fun TaskPlan.slots(): Map<Slot, String> =
    (captures + spilled).mapIndexed { index, slot -> slot to "slot_$index" }.toMap()

internal fun taskFrame(program: Program, fn: PhysicalFunction, plan: TaskPlan): Z {
    val slots = plan.slots()
    val writer = AstBody(program, fn.copy(result = Scalar.BOOL), slots)
    val self = id("kzt_self")
    val blocks = plan.phases.mapIndexed { index, statements ->
        val lines = writer.statements(statements).toMutableList()
        if (index == plan.phases.lastIndex) {
            val value = writer.expression(plan.result)
            if (plan.result.type == Scalar.NEVER) lines += value else {
                lines += self.dot("answer").assign(value)
                lines += ret(result("value", bool(true)))
            }
        } else {
            lines += self.dot("pc").assign(num(index + 1))
            lines += ret(result("value", bool(false)))
        }
        arm(num(index), ZBlock(lines))
    }
    val roots = writer.frame(emptyList())
    val context = if (writer.usesRootAllocator) "kzt_ctx" else "_"
    val cleanup = AstBody(program, fn.copy(result = Scalar.UNIT), slots)
    val finalizer = cleanup.statements(plan.cleanup)
    val receiver = "kzt_self" to ZPtr(invoke("@This"))
    val heap = ZPtr(id("kzt_GC").dot("Heap"))
    val failure = self.dot("failure")
    val members = buildList<Z> {
        add(FieldDecl("pc", id("usize"), num(0)))
        add(FieldDecl("answer", id("i32"), num(0)))
        add(FieldDecl("failure", Prefix("?", id("kzt_Throwable")), id("null")))
        add(FieldDecl("started", id("bool"), bool(false)))
        for ((slot, member) in slots) add(FieldDecl(member, Prefix("?", ty(slot.type)), id("null")))
        add(Binding(false, "portable", null, bool(false), public = true))
        val dispatch = Switch(self.call("run", id("heap").call("allocator")), listOf(
            Case("value", "done", id("done")),
            Case("failure", "cause", block(failure.assign(id("cause")), ret(err("TaskFailed"))))
        ), true)
        add(ZFn("", "advance", listOf(receiver, "heap" to heap), id("bool"),
            block(self.dot("started").assign(bool(true)), ret(dispatch)), inferredError = true, public = true))
        add(ZFn("", "run", listOf(receiver, context to allocatorType()), invoke("kzt_Result", id("bool")),
            ZBlock(roots + Switch(self.dot("pc"), blocks + arm(null, id("unreachable")), true))))
        add(ZFn("", "cleanup", listOf(receiver, "_" to heap, "_" to id("kzt_tasks").dot("Status")), id("void"),
            ZBlock(listOf(ZIf(self.dot("started").not(), ret())) + cleanup.frame(emptyList()) + finalizer),
            inferredError = true, public = true))
    }
    return letZ(name(plan.frameName), Container(members))
}

internal fun AstBody.startTask(plan: TaskPlan): List<Z> {
    val handle = name(plan.handle)
    val slots = plan.slots()
    val args = record(null, plan.captures.map { slots.getValue(it) to expression(Read(it)) })
    val type = id("kzt_tasks").call("Task", id("kzt_GC"), id(name(plan.frameName)))
    val cancel = ZIf(id(handle).call("requestCancel"), id("_").assign(id(handle).call("step").catching(id("unreachable"))))
    return listOf(type.undefinedVar(handle),
        id(handle).call("start", id("kzt_current").present(), args).catching(flow.fault(ThrowableTypes.state)),
        defer(block(cancel)))
}

internal fun AstBody.stepTask(value: StepTask): Z {
    val label = temp()
    val task = id(name(value.plan.handle))
    val state = invoke("kzt_error", num(ThrowableTypes.state.code), id("null"))
    val step = task.call("step").catching(flow.fail(task.dot("frame").dot("failure").op("orelse", state))).group()
    return when (value.op) {
        TaskOp.RESUME -> step.eq(tag("done")).group()
        TaskOp.CANCEL -> ZBlock(listOf(ZIf(task.call("requestCancel").not(), leave(label, bool(false))),
            id("_").assign(step), leave(label, bool(true))), label)
        TaskOp.RESULT -> ZIf(task.dot("status").eq(tag("done")), task.dot("frame").dot("answer"), flow.fail(state)).group()
    }
}
