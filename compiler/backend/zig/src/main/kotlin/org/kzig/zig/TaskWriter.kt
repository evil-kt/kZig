package org.kzig.zig

import org.kzig.ir.*
import org.kzig.ir.Function

private fun TaskPlan.fields(): Map<Slot, String> =
    (captures + spilled).mapIndexed { index, slot -> slot to "slot_$index" }.toMap()

internal fun taskFrame(program: Program, fn: Function, plan: TaskPlan): List<String> {
    val fields = plan.fields()
    val writer = BodyWriter(program, fn.copy(result = Scalar.BOOL), fields)
    val blocks = plan.phases.mapIndexed { index, statements ->
        val last = index == plan.phases.lastIndex
        val lines = mutableListOf(writer.statements(statements))
        if (last) {
            val value = writer.expression(plan.result)
            if (plan.result.type == Scalar.NEVER) {
                lines += "$value;"
            } else {
                lines += "kzt_self.answer = $value;"
                lines += "return .{ .value = true };"
            }
        } else {
            lines += "kzt_self.pc = ${index + 1};"
            lines += "return .{ .value = false };"
        }
        lines.filter { it.isNotBlank() }.joinToString("\n")
    }
    val roots = writer.frame(emptyList())
    val context = if (writer.usesRootAllocator) "kzt_ctx" else "_"
    val cleanup = BodyWriter(program, fn.copy(result = Scalar.UNIT), fields)
    val finalizer = cleanup.statements(plan.cleanup)
    return buildString {
        appendLine("const ${name(plan.frameName)} = struct {")
        appendLine("    pc: usize = 0,")
        appendLine("    answer: i32 = 0,")
        appendLine("    failure: ?kzt_Throwable = null,")
        appendLine("    started: bool = false,")
        for ((slot, member) in fields) appendLine("    $member: ?${type(slot.type)} = null,")
        appendLine("    pub const portable = false;")
        appendLine("    pub fn advance(kzt_self: *@This(), heap: *kzt_GC.Heap) !bool {")
        appendLine("        kzt_self.started = true;")
        appendLine("        return switch (kzt_self.run(heap.allocator())) {")
        appendLine("            .value => |done| done,")
        appendLine("            .failure => |cause| { kzt_self.failure = cause; return error.TaskFailed; },")
        appendLine("        };")
        appendLine("    }")
        appendLine("    fn run(kzt_self: *@This(), $context: kzt_std.mem.Allocator) kzt_Result(bool) {")
        for (line in roots) appendLine("        $line")
        appendLine("        switch (kzt_self.pc) {")
        for ((index, body) in blocks.withIndex()) {
            appendLine("            $index => {")
            appendLine(body.prependIndent("                "))
            appendLine("            },")
        }
        appendLine("            else => unreachable,")
        appendLine("        }")
        appendLine("    }")
        appendLine("    pub fn cleanup(kzt_self: *@This(), _: *kzt_GC.Heap, _: kzt_tasks.Status) !void {")
        appendLine("        if (!kzt_self.started) return;")
        for (line in cleanup.frame(emptyList())) appendLine("        $line")
        if (finalizer.isNotBlank()) appendLine(finalizer.prependIndent("        "))
        appendLine("    }")
        append("};")
    }.lines()
}

internal fun startTask(plan: TaskPlan, flow: ControlFlow, read: (Expression) -> String): String {
    val handle = name(plan.handle)
    val fields = plan.fields()
    val args = plan.captures.joinToString { ".${fields.getValue(it)} = ${read(Read(it))}" }
    return """
        var $handle: kzt_tasks.Task(kzt_GC, ${name(plan.frameName)}) = undefined;
        $handle.start(kzt_current.?, .{ $args }) catch ${flow.fault(ThrowableTypes.state)};
        defer {
            if ($handle.requestCancel()) _ = $handle.step() catch unreachable;
        }
    """.trimIndent()
}

internal fun stepTask(value: StepTask, flow: ControlFlow, label: String): String {
    val task = name(value.plan.handle)
    val state = "kzt_error(${ThrowableTypes.state.code}, null)"
    val step = "($task.step() catch ${flow.fail("$task.frame.failure orelse $state")})"
    return when (value.op) {
        TaskOp.RESUME -> "($step == .done)"
        TaskOp.CANCEL -> "$label: { if (!$task.requestCancel()) break :$label false; _ = $step; break :$label true; }"
        TaskOp.RESULT -> "(if ($task.status == .done) $task.frame.answer else ${flow.fail(state)})"
    }
}
