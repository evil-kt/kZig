package org.kzig.zig

import org.kzig.core.SourceSpan
import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

/** Keep all non-local exits on the same path through finally and GC protection. */
internal class ControlFlow(private val body: AstBody, private val fn: PhysicalFunction) {
    private val program get() = body.program
    val throwing = fn.symbol in program.throwing
    private var current = fn.location
    private data class Handler(val label: String, val loopDepth: Int)
    private data class InlineTarget(val label: String, val handler: Handler?)
    private var handler: Handler? = null
    private val active = linkedMapOf<Int, InlineTarget>()
    private var depth = 0

    fun <T> site(at: SourceSpan?, emit: () -> T): T {
        val prior = current
        if (at != null) current = at
        return try { emit() } finally { current = prior }
    }

    fun note(value: Z, site: SourceSpan?, initial: Boolean): Z {
        if (!program.traces) return value
        val at = site ?: current
        val location = fields("function" to string(fn.sourceName), "file" to string(at.path.replace('\\','/')),
            "line" to num(at.start.line), "column" to num(at.start.column))
        return invoke("kzt_note", value, location, bool(initial))
    }

    fun returns(value: Z): Z = when {
        handler != null -> leave(handler!!.label, result("returned", value))
        throwing -> ret(result("value", value))
        value == UnitLiteral -> ret()
        else -> ret(value)
    }

    fun fail(value: Z): Z {
        val pending = result("failure", value)
        return handler?.let { leave(it.label, pending) } ?: ret(pending)
    }

    fun fault(kind: ExceptionType) = fail(note(invoke("kzt_error", num(kind.code), id("null")), null, true))
    fun allocate(value: Z) = value.catching(fault(ThrowableTypes.memory)).group()

    fun call(value: Z, neverReturns: Boolean = false, site: SourceSpan? = null): Z {
        val ok = body.temp()
        val failure = body.temp()
        val success = if (neverReturns) Case("value", null, id("unreachable")) else Case("value", ok, id(ok))
        return Switch(value, listOf(success, Case("failure", failure, fail(note(id(failure), site, false)))))
    }

    fun <T> inLoop(emit: () -> T): T {
        depth++
        return try { emit() } finally { depth-- }
    }

    fun inlineBlock(id: Int?, label: String, render: () -> List<Z>): List<Z> {
        if (id == null) return render()
        active[id] = InlineTarget(label, handler)
        return try { render() } finally { active.remove(id) }
    }

    fun jump(action: Jump): Z {
        if (action is Jump.Inline) {
            val target = active.getValue(action.id)
            if (handler == target.handler) return leave(target.label)
            return leave(requireNotNull(handler).label, result("inline_jump", num(action.id)))
        }
        if (depth == 0) return id("unreachable")
        val block = handler
        if (block == null || block.loopDepth != depth)
            return ZExit(if (action == Jump.BREAK) "break" else "continue")
        return leave(block.label, tag(if (action == Jump.BREAK) "breaking" else "continuing"))
    }

    private fun capture(label: String, expr: Expression): Z {
        val previous = handler
        handler = Handler(label, depth)
        return try {
            val value = body.expression(expr)
            if (expr.type == Scalar.NEVER) terminal(expr, value) else leave(label, result("value", value))
        } finally {
            handler = previous
        }
    }

    fun matches(code: Z, target: ExceptionType) =
        program.exceptions.filter { it.extends(target) }.map { code.eq(num(it.code)) }.joined("or", false).group()

    fun attempt(e: Try): Z {
        val label = body.temp()
        val first = body.temp()
        fun payload(t: KType) = if (t == Scalar.NEVER) id("void") else ty(t)
        val flow = invoke("kzt_Flow", payload(e.type), payload(fn.result))
        val inner = body.temp()
        val lines = mutableListOf<Z>(letZ(first, ZBlock(listOf(capture(inner, e.body)), inner), flow))
        val selected = if (e.handlers.isEmpty()) first else {
            val output = body.temp()
            val handle = body.temp()
            val arms = buildList<Z> {
                val failure = id(first).dot("failure")
                for (arm in e.handlers) {
                    val test = id(first).eq(tag("failure")).op("and", matches(failure.dot("code"), arm.type))
                    add(ZIf(test, ZBlock(buildList {
                        if (arm.slot.read) {
                            val binding = name(arm.slot.name)
                            add(letZ(binding, failure))
                            addAll(body.protect(binding, arm.type))
                        }
                        add(capture(handle, arm.body))
                    })))
                }
                add(leave(handle, id(first)))
            }
            lines += letZ(output, ZBlock(arms, handle), flow)
            output
        }
        if (e.cleanup.isNotEmpty()) lines += body.protectPending(selected, e.type, fn.result)
        val unconditional = e.cleanup.terminates()
        if (unconditional) lines += id("_").assign(cast(flow, id(selected)))
        lines += body.statements(e.cleanup)
        if (!unconditional) {
            val p = body.temp()
            val arms = buildList {
                add(if (e.type == Scalar.NEVER) Case("value", null, id("unreachable")) else Case("value", p, id(p)))
                add(Case("failure", p, fail(id(p))))
                add(Case("returned", p, returns(id(p))))
                add(Case("breaking", null, jump(Jump.BREAK)))
                add(Case("continuing", null, jump(Jump.CONTINUE)))
                if (active.isEmpty()) add(Case("inline_jump", null, id("unreachable")))
                else {
                    val routes = active.keys.map { arm(num(it), jump(Jump.Inline(it))) } + arm(null, id("unreachable"))
                    add(Case("inline_jump", p, Switch(id(p), routes, true)))
                }
            }
            lines += leave(label, Switch(id(selected), arms, true))
        }
        return ZBlock(lines, label.takeUnless { unconditional })
    }
}

internal fun terminal(expr: Expression, node: Z): Z =
    if (expr is Raise || expr is org.kzig.ir.Exit) node else node.group()
