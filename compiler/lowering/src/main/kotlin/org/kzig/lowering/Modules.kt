package org.kzig.lowering

import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithVisibility
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.kzig.core.*

internal class ModuleGraph(
    private val edges: Map<String, Set<String>>,
    val sdkBridges: Set<IrCall>,
    val sdk: Sdk?,
) {
    fun check(from: SourceSpan, to: SourceSpan, target: IrDeclarationWithVisibility, symbol: String) {
        if (from.module == to.module || to.module == "<builtins>") return
        val reason = when {
            to.module == STDLIB_MODULE && target.visibility == DescriptorVisibilities.PUBLIC -> return
            to.module !in edges[from.module].orEmpty() -> "missing source dependency"
            target.visibility != DescriptorVisibilities.PUBLIC -> "cannot access ${target.visibility} declaration"
            else -> return
        }
        throw CompilationError(Diagnostic(
            Stage.IR, "$reason '$symbol' in module '${to.module}' from '${from.module}'", from,
            related = listOf(to),
        ))
    }
}
