package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function

/** A writable projected receiver borrows the enclosing record and the
 * compiler carries its logical path. No temporary or delayed writeback. */
internal fun Program.planProjectedMethods(): Program {
    if (records.none { it.layout.flattened }) return this
    val targets = functions.associateBy { it.symbol }
    val variants = linkedMapOf<ProjectedMethod, String>()
    val pending = ArrayDeque<ProjectedMethod>()
    fun inspect(fn: Function, method: ProjectedMethod?) {
        val self = method?.bind(fn.parameters.first())
        object : Walker() {
            override fun expression(e: Expression) {
                if (e is Address && e.storage.fieldLocation(self)?.physical?.projected == true) {
                    throw CompilationError(Diagnostic(Stage.IR,
                        "cannot take the address of an @Inline receiver or projection", e.location))
                }
                if (e is Call) {
                    val target = targets.getValue(e.symbol)
                    val receiver = target.parameters.firstOrNull()
                    if (target.member && receiver?.written == true) {
                        val loc = e.arguments.first().fieldLocation(self)
                        if (loc != null && loc.physical.projected) {
                            if (receiver.promoted || target.tasks.isNotEmpty()) {
                                throw CompilationError(Diagnostic(Stage.IR,
                                    "@Inline receiver needs independent storage in ${target.sourceName}",
                                    e.location, related = listOf(target.location)))
                            }
                            val view = ProjectedMethod(e.symbol, loc.owner, loc.path)
                            if (view !in variants) {
                                pending.addLast(view)
                                variants[view] = "kzt_projection_${variants.size}"
                            }
                        }
                    }
                }
                super.expression(e)
            }
        }.statements(fn.body)
    }
    functions.forEach { inspect(it, null) }
    while (pending.isNotEmpty()) {
        val view = pending.removeFirst()
        inspect(targets.getValue(view.symbol), view)
    }
    return copy(projectedMethods = variants)
}
