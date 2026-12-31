package org.kzig.analysis

import org.kzig.ir.*
import org.kzig.ir.Function
import org.kzig.ir.RegionDecision.*

/**
 * Compare only copies that survive whole-function sharing and reachability.
 * A cost unit is one static template operation, never a machine-code byte.
 * The optional lowerer uses the same cost model plus stricter safety checks.
 */
internal class RegionAnalyzer(
    private val program: Program,
    private val dependencies: GenericDependencies,
) {
    private val model = RegionCostModel()
    private val signatures = program.logicalFunctions.asSequence().filter { it.implementation in program.bySymbol }
        .distinctBy { it.symbol }.groupingBy { it.declaration }.eachCount()
    private val physical = program.functions.filter { it.instance != null }.groupBy { it.instance!!.declaration }
    private val resolved = dependencies.resolutions.associateBy { it.symbol }

    fun analyze(plan: RegionPlan): RegionReport {
        val functions = plan.templates.map { input ->
            val template = dependencies.declarations[input.template].template
            val decl = template.declaration
            val bodies = physical[decl].orEmpty()
            RegionAnalysis(template.id, decl.name, signatures[decl] ?: 0, bodies.map { it.symbol },
                input.regions.map { cost(it, bodies) })
        }
        var total = 0L
        var shared = 0L
        var regions = 0
        var candidates = 0
        var duplicates = 0L
        var boundary = 0L
        for (fn in functions) for (item in fn.regions) {
            regions++
            val weight = item.region.operations.toLong()
            total += weight * item.copies
            shared += weight * (fn.signatures - item.copies).coerceAtLeast(0)
            if (item.decision == CANDIDATE) {
                candidates++
                duplicates += item.duplicateOps
                boundary += item.boundaryOps
            }
        }
        return RegionReport(functions, RegionStats(functions.size, regions, total, shared,
            candidates, duplicates, boundary, duplicates - boundary), model)
    }

    private fun key(region: SpecializationRegion, fn: Function): Any {
        val binding = resolved[fn.symbol] ?: return fn.symbol
        if (RegionLimit.PINNED in region.limits || RegionLimit.UNKNOWN in region.limits)
            return fn.symbol
        val facts = region.sites.map { binding.facts[it] }
        val calls = region.calls.map { binding.targets[it] }
        if (facts.any { dependencies.facts[it] == "unknown" } || calls.any { it == "unknown" || it == "inline" })
            return fn.symbol
        // Retain the nominal ABI at non-scalar boundaries. A different, unused
        // type argument cannot split a K-only or V-only region.
        val slots = region.parameters.map { fn.genericArguments[it] }
        return Triple(facts, calls, slots)
    }

    private fun cost(region: SpecializationRegion, bodies: List<Function>): RegionCost {
        val n = bodies.size
        val ids = when {
            n <= 1 || region.limits.isEmpty() && region.parameters.isEmpty() -> List(n) { 0 }
            else -> {
                val keys = mutableMapOf<Any, Int>()
                bodies.map { keys.getOrPut(key(region, it)) { keys.size } }
            }
        }
        val groups = ids.groupingBy { it }.eachCount().values.toList()
        val repeated = groups.filter { it > 1 }
        val ops = region.operations.toLong()
        val duplicate = repeated.sumOf { (it - 1) * ops }
        // One call and one transfer per scalar input/output at each site,
        // plus one return per helper. No assumed dynamic loop trip count.
        val bridge = repeated.sumOf { model.boundary(region, it) }
        val decision = when {
            n == 0 -> UNREACHED
            n == 1 -> SINGLE_BODY
            RegionLimit.PINNED in region.limits -> PINNED
            repeated.isEmpty() && region.parameters.isNotEmpty() && RegionLimit.UNKNOWN !in region.limits -> DISTINCT
            region.limits.isNotEmpty() || region.parameters.isNotEmpty() -> BLOCKED
            ops < model.minimumOperations -> TOO_SMALL
            duplicate <= bridge -> COST
            else -> CANDIDATE
        }
        return RegionCost(region, ids, groups, n, duplicate, bridge,
            if (decision == CANDIDATE) duplicate - bridge else 0L, decision)
    }

}

internal fun StringBuilder.appendRegions(report: RegionReport) {
    appendLine(report.stats)
    appendLine(report.model)
    for (fn in report.functions) {
        appendLine("regions #${fn.template} ${fn.name} signatures=${fn.signatures} bodies=${fn.implementations.size}")
        val template = fn.template
        for (item in fn.regions) {
            val r = item.region
            fun ports(values: List<RegionValue>) = values.joinToString(",", "[", "]") { "${it.name}:${it.type}" }
            append("  region $template.${r.id} ${r.kind} ops=${r.operations} loops=${r.loops} branches=${r.branches}")
            append(" in=${ports(r.inputs)} out=${ports(r.outputs)} parameters=${r.parameters}")
            append(" sites=${r.sites} calls=${r.calls} groups=${item.groups} ${item.decision}")
            append(" duplicate=${item.duplicateOps} boundary=${item.boundaryOps} savings=${item.estimatedSavings}")
            appendLine(" limits=${r.limits} @ ${r.source}")
        }
    }
}
