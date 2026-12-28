package org.kzig.analysis

import org.kzig.core.SourceSpan
import org.kzig.ir.*
import org.kzig.ir.Function

data class TraceStep(val function: String, val location: SourceSpan, val reason: String)
data class EscapeTrace(val steps: List<TraceStep>) {
    fun render() = steps.joinToString(" -> ") { "${it.function} (${it.location})" } + " · " + steps.last().reason
}

/** A reverse breadth-first traversal finds a shortest witness for the fixed
 * escape grade. Cycles are visited once, and call sites keep source offsets. */
fun Program.escapeTraces(): Map<String, EscapeTrace> {
    data class Caller(val function: Function, val location: SourceSpan)
    val callers = mutableMapOf<String, MutableList<Caller>>()
    val paths = linkedMapOf<String, EscapeTrace>()
    val queue = ArrayDeque<String>()
    for (fn in functions) {
        val grade = effects.getValue(fn.symbol).escape
        if (grade == Escape.NONE) continue
        fun terminal(kind: Escape, site: SourceSpan, why: String) {
            if (grade != kind || fn.symbol in paths) return
            paths[fn.symbol] = EscapeTrace(listOf(TraceStep(fn.sourceName, site, why)))
            queue.addLast(fn.symbol)
        }
        if (fn.linkage == Linkage.EXTERNAL) {
            terminal(grade, fn.location, if (fn.noEscape) "external @NoEscape" else "unverified external call")
            continue
        }
        fun edge(symbol: String, site: SourceSpan) {
            if (effects.getValue(symbol).escape == grade) callers.getOrPut(symbol) { mutableListOf() } += Caller(fn, site)
        }
        object : Walker() {
            override fun expression(e: Expression) {
                when (e) {
                    is Call -> edge(e.symbol, e.location)
                    is VirtualCall -> e.targets.values.forEach { edge(it, e.location) }
                    is Shared -> terminal(if (e.op.changesRoots) Escape.READ_WRITE else Escape.READ_ONLY, e.location, "shared ${e.op}")
                    is Region -> if (e.kind == RegionKind.GLOBAL) terminal(Escape.READ_ONLY, e.location, "GlobalMemory")
                    is ParallelInt -> terminal(Escape.READ_WRITE, e.location, "parallel worker group")
                    is MonotonicNanos -> terminal(Escape.READ_ONLY, e.location, "host clock")
                    is ReadLine -> terminal(Escape.READ_WRITE, e.location, "host input")
                    is Print -> terminal(Escape.READ_WRITE, e.location, "host output")
                    is TextCall -> when (e.op) {
                        TextOp.READ_UTF8 -> terminal(Escape.READ_ONLY, e.location, "foreign UTF-8 input")
                        TextOp.WRITE_UTF8 -> terminal(Escape.READ_WRITE, e.location, "foreign UTF-8 output")
                        else -> Unit
                    }
                    else -> Unit
                }
                super.expression(e)
            }
        }.statements(fn.body)
    }
    while (queue.isNotEmpty()) {
        val symbol = queue.removeFirst()
        val suffix = paths.getValue(symbol)
        for ((fn, at) in callers[symbol].orEmpty()) {
            if (fn.symbol in paths) continue
            paths[fn.symbol] = EscapeTrace(listOf(TraceStep(fn.sourceName, at, "call")) + suffix.steps)
            queue.addLast(fn.symbol)
        }
    }
    return paths
}
