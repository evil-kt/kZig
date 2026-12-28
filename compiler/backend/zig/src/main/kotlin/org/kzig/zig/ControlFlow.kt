package org.kzig.zig

import org.kzig.ir.*
import org.kzig.core.SourceSpan
import org.kzig.ir.Function

/** A Zig block statement has no trailing semicolon. Parenthesize it when
 * used as a terminal expression. Return and break keep statement syntax. */
internal fun terminalStatement(value: Expression, code: String): String =
    if (value is Raise || value is Exit) "$code;" else "($code);"

internal fun List<Statement>.terminates(): Boolean = when (val last = lastOrNull()) {
    is Return, is Jump -> true
    is Evaluate -> last.value.type == Scalar.NEVER
    is Branch -> last.arms.lastOrNull()?.first == BooleanLiteral(true) && last.arms.all { it.second.terminates() }
    else -> false
}

/** Capture an exit crossing a try boundary, then redispatch it after finally.
 * Zig defer handles resource cleanup in both the normal and captured paths. */
internal class ControlFlow(
    private val program: Program,
    private val fn: Function,
    private val temp: () -> String,
    private val expression: (Expression) -> String,
    private val statements: (List<Statement>) -> String,
    private val protectPending: (String, KType, KType) -> List<String>,
    private val protect: (String, KType?) -> String,
) {
    val throwing = fn.symbol in program.throwing
    private var current = fn.location

    fun site(at: SourceSpan?, emit: () -> String): String {
        val prior = current
        if (at != null) current = at
        return try { emit() } finally { current = prior }
    }

    fun note(value: String, site: SourceSpan?, initial: Boolean): String {
        if (!program.traces) return value
        val at = site ?: current
        val source = quoted(at.path.replace('\\', '/'))
        val data = ".{ .function = ${quoted(fn.sourceName)}, .file = $source, .line = ${at.start.line}, .column = ${at.start.column} }"
        return "kzt_note($value, $data, $initial)"
    }
    private data class Handler(val label: String, val loopDepth: Int)
    private var handler: Handler? = null
    private var depth = 0
    private val result = if (fn.result == Scalar.NEVER) "void" else type(fn.result)

    fun returns(value: String): String = when {
        handler != null -> "break :${handler!!.label} .{ .returned = $value }"
        throwing -> "return .{ .value = $value }"
        value == "{}" -> "return"
        else -> "return $value"
    }

    fun fail(value: String): String = if (handler != null) "break :${handler!!.label} .{ .failure = $value }"
        else "return .{ .failure = $value }"

    fun fault(kind: ExceptionType): String = fail(note("kzt_error(${kind.code}, null)", null, true))

    fun allocate(value: String) = "($value catch ${fault(ThrowableTypes.memory)})"

    fun call(value: String, neverReturns: Boolean = false, site: SourceSpan? = null): String {
        val ok = temp()
        val err = temp()
        val success = if (neverReturns) "unreachable" else "|$ok| $ok"
        return "switch ($value) { .value => $success, .failure => |$err| ${fail(note(err, site, false))} }"
    }

    fun loop(body: List<Statement>): String {
        depth++
        return try { statements(body) } finally { depth-- }
    }

    private data class InlineTarget(val label: String, val handler: Handler?)
    private val active = linkedMapOf<Int, InlineTarget>()

    fun inlineBlock(id: Int?, label: String, render: () -> String): String {
        if (id == null) return render()
        active[id] = InlineTarget(label, handler)
        return try { render() } finally { active.remove(id) }
    }

    fun jump(action: Jump): String {
        if (action is Jump.Inline) {
            val target = active.getValue(action.id)
            if (handler == target.handler) return "break :${target.label}"
            return "break :${requireNotNull(handler).label} .{ .inline_jump = ${action.id} }"
        }
        if (depth == 0) return "unreachable"
        val block = handler
        val keyword = if (action == Jump.BREAK) "break" else "continue"
        if (block == null || block.loopDepth != depth) return keyword
        return "break :${block.label} ." + if (action == Jump.BREAK) "breaking" else "continuing"
    }

    private fun capture(label: String, body: Expression): String {
        val previous = handler
        handler = Handler(label, depth)
        return try {
            val value = expression(body)
            if (body.type == Scalar.NEVER) {
                // A block expression ending with throw/return never produces a normal value.
                terminalStatement(body, value)
            } else "break :$label .{ .value = $value };"
        } finally {
            handler = previous
        }
    }

    fun matches(code: String, target: ExceptionType): String =
        program.exceptions.filter { it.extends(target) }.joinToString(" or ", "(", ")") { "$code == ${it.code}" }

    fun attempt(e: Try): String {
        val label = temp()
        val first = temp()
        val field = if (e.type == Scalar.NEVER) "void" else type(e.type)
        val flow = "kzt_Flow($field, $result)"
        val inner = temp()
        val lines = mutableListOf("const $first: $flow = $inner: {\n${capture(inner, e.body).prependIndent("    ")}\n};")
        val selected = if (e.handlers.isEmpty()) first else {
            val output = temp()
            val handle = temp()
            lines += "const $output: $flow = $handle: {"
            for (arm in e.handlers) {
                lines += "    if ($first == .failure and ${matches("$first.failure.code", arm.type)}) {"
                if (arm.slot.read) {
                    val binding = name(arm.slot.name)
                    lines += ("const $binding = $first.failure;" + protect(binding, arm.type)).prependIndent("        ")
                }
                lines += capture(handle, arm.body).prependIndent("        ")
                lines += "    }"
            }
            lines += "    break :$handle $first;"
            lines += "};"
            output
        }
        if (e.cleanup.isNotEmpty()) lines += protectPending(selected, e.type, fn.result)
        val unconditional = e.cleanup.terminates()
        if (unconditional) lines += "_ = @as($flow, $selected);"
        if (e.cleanup.isNotEmpty()) lines += statements(e.cleanup)
        if (!unconditional) {
            val payload = temp()
            lines += "break :$label switch ($selected) {"
            lines += if (e.type == Scalar.NEVER) "    .value => unreachable," else "    .value => |$payload| $payload,"
            lines += "    .failure => |$payload| ${fail(payload)},"
            lines += "    .returned => |$payload| ${returns(payload)},"
            lines += "    .breaking => ${jump(Jump.BREAK)},"
            lines += "    .continuing => ${jump(Jump.CONTINUE)},"
            if (active.isEmpty()) lines += "    .inline_jump => unreachable,"
            else {
                lines += "    .inline_jump => |$payload| switch ($payload) {"
                for (id in active.keys) lines += "        $id => ${jump(Jump.Inline(id))},"
                lines += "        else => unreachable,"
                lines += "    },"
            }
            lines += "};"
        }
        val prefix = if (unconditional) "" else "$label: "
        return "$prefix{\n${lines.joinToString("\n").prependIndent("    ")}\n}"
    }
}
