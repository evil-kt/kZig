@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.kzig.ir.*

/** K2 symbols are used only during the current lowering. They never enter an index. */
internal class ScalarSlice(
    val template: Int, val region: SpecializationRegion,
    val first: Int, val last: Int,
    val input: IrValueSymbol?, val seed: IrCall?, val output: IrValueSymbol?,
) {
    val symbol = "kzt_partial_${template}_${region.id}"
    var helper: PhysicalFunction? = null
    val inPlace get() = output != null && output == input
    var mutatesInput = false
        private set

    /** Independent safety check on the exact statements. Liveness is a cost
     * estimate: it alone cannot rule out address-taking or a later overwrite. */
    fun safe(fn: IrSimpleFunction): Boolean {
        val statements = (fn.body as? IrBlockBody)?.statements ?: return false
        if (output == null && (last != statements.lastIndex || statements[last] !is IrReturn)) return false
        if (output != null && !inPlace && output.owner !in statements.subList(first, last + 1)) return false
        val locals = mutableSetOf<IrValueSymbol>()
        val reads = mutableSetOf<IrValueSymbol>()
        val writes = mutableSetOf<IrValueSymbol>()
        var seedCount = 0
        var ok = true
        val check = object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!ok) return
                if (element === seed) { seedCount++; return }
                when (element) {
                    is IrGetValue -> reads += element.symbol
                    is IrSetValue -> writes += element.symbol
                    is IrVariable -> {
                        if (!element.type.isPrimitiveType() || element.type.isNullable() || element.initializer == null) ok = false
                        locals += element.symbol
                    }
                    is IrCall -> if (!RegionCollector.scalarOperation(element) || element.typeArguments.isNotEmpty()) ok = false
                    is IrReturn -> if (output != null || element !== statements[last] || element.returnTargetSymbol != fn.symbol) ok = false
                    is IrTypeOperatorCall -> if (element.operator != IrTypeOperator.IMPLICIT_COERCION_TO_UNIT) ok = false
                    is IrConst, is IrLoop, is IrWhen, is IrBranch, is IrBlock, is IrComposite -> Unit
                    else -> ok = false
                }
                if (ok) element.acceptChildrenVoid(this)
            }
        }
        for (i in first..last) statements[i].accept(check, null)
        if (!ok || seedCount != (if (seed == null) 0 else 1)) return false
        if (reads.any { it !in locals && it != input } || writes.any { it !in locals && it != input }) return false
        mutatesInput = input != null && input in writes
        if (mutatesInput && (input?.owner as? IrVariable)?.isVar != true) return false
        if (input != null && input !in reads && !inPlace) return false
        // The wrapper recreates only the single output. All other internal
        // locals must disappear completely, including uses captured by lambdas.
        val hidden = locals - listOfNotNull(output).toSet()
        fun disjoint(range: IntRange, symbols: Set<IrValueSymbol>): Boolean {
            if (symbols.isEmpty()) return true
            val visit = object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (element is IrValueAccessExpression && element.symbol in symbols) ok = false
                    if (ok) element.acceptChildrenVoid(this)
                }
            }
            for (i in range) statements[i].accept(visit, null)
            return ok
        }
        // A prior exposure of the mutable seed could leave an observing alias.
        if (mutatesInput) {
            val seedSlot = setOfNotNull(input)
            if (!disjoint(0 until first, seedSlot)) return false
            if (!inPlace && !disjoint(last + 1..statements.lastIndex, seedSlot)) return false
        }
        return disjoint(last + 1..statements.lastIndex, hidden)
    }
}

/** Use only known edges. An opaque or unproven route cannot justify extraction.
 * Distinct logical calls to the same physical carrier count once. */
internal fun regionImplementations(
    functions: List<PhysicalFunction>,
    instances: Map<Pair<IrSimpleFunction, List<KType>>, LogicalFunction>,
    deferred: List<Pair<IrSimpleFunction, List<KType>>>,
    targets: Map<String, List<String>>,
): Map<IrSimpleFunction, List<String>> {
    // There is exactly one representative per group. Counting it directly
    // avoids both per-signature deduplication and a graph walk for singleton-only programs.
    val groups = mutableMapOf<IrSimpleFunction, MutableList<String>>()
    for (key in deferred) {
        val fn = instances.getValue(key)
        if (fn.implementation == fn.symbol) groups.getOrPut(key.first) { mutableListOf() }.add(fn.symbol)
    }
    if (groups.values.none { it.size > 1 }) return groups
    val live = mutableSetOf<String>()
    val queue = ArrayDeque<String>()
    functions.filter { it.linkage == Linkage.EXPORT }.forEach { queue.addLast(it.symbol) }
    if (queue.isEmpty()) return groups
    val graph = functions.associate { it.symbol to it.calls }
    val owners = instances.values.associate { it.symbol to it.implementation }
    while (queue.isNotEmpty()) {
        val raw = queue.removeFirst()
        val symbol = owners[raw] ?: raw
        if (!live.add(symbol)) continue
        graph[symbol]?.forEach(queue::addLast)
        targets[symbol]?.forEach(queue::addLast)
    }
    for (copies in groups.values) copies.retainAll(live)
    return groups
}
