package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*

/** Report the pre-body partition after reachability. No IR comparison or
 * second round of merging is needed here. */
internal class Specializations(private val program: Program, private val planner: FunctionPlanner) {
    fun select(detailed: Boolean): Program {
        val functions = program.functions.filter { it.instance != null }
        val byDeclaration = functions.groupBy { it.instance!!.declaration }
        val logicals = program.logicalFunctions.filter { it.implementation in program.bySymbol }
        val aliases = program.implementations.filterValues { it in program.bySymbol }
        val readers = program.fieldReaders.filterKeys { it in program.bySymbol }
        val uses = program.genericUses.groupBy { it.declaration }
        val diagnostics = mutableListOf<Diagnostic>()
        val summaries = program.genericSummaries.map { summary ->
            val decl = summary.declaration
            val instances = uses.getValue(decl)
            val bodies = byDeclaration[decl]
            val count = if (decl.function) bodies?.size else null
            val layouts = if (decl.function) null else instances.mapNotNull { it.record }.map(planner::recordShape).distinct().size
            if (summary.instances > decl.limit.count) {
                val realized = (count ?: layouts)?.let {
                    val noun = if (decl.function) "implementation" else "layout"
                    ", $it $noun${if (it == 1) "" else "s"}"
                }.orEmpty()
                val message = "EXCESSIVE_SPECIALIZATION: ${decl.name} has ${summary.instances} argument combinations" +
                    realized + " (limit ${decl.limit.count})"
                val crossing = instances[decl.limit.count].at
                val diagnostic = Diagnostic(Stage.IR, message, decl.source,
                    if (decl.limit.strict) Severity.ERROR else Severity.WARNING,
                    related = (listOf(crossing) + instances.map { it.at }).distinct().take(4))
                if (decl.limit.strict) throw CompilationError(diagnostic)
                diagnostics += diagnostic
            }
            summary.copy(implementations = count, layouts = layouts)
        }
        val referenceGroups = aliases.values.filterTo(mutableSetOf()) { symbol ->
            program.bySymbol.getValue(symbol).instance!!.arguments.all { it.byReference }
        }
        val selected = program.functions.filter { it.genericArguments.isNotEmpty() }
        val erased = selected.count { it.symbol in referenceGroups || it.genericArguments.all { type -> type is DynamicType } }
        val stats = program.stats.copy(
            valueInstances = selected.size - erased, erasedInstances = erased,
            logicalFunctions = logicals.size, emittedFunctions = functions.size,
            reusedFunctions = logicals.size - functions.size,
        )
        val dependencies = program.dependencyPlan?.let { plan ->
            fun resolve() = DependencyResolver(program, planner.layouts, aliases, planner::shape).resolve(plan, detailed)
            plan.profile?.measure(::resolve) ?: resolve()
        }
        val regions = program.dependencyPlan?.regions?.let { plan ->
            fun analyze() = if (plan.templates.isEmpty()) RegionReport(emptyList(),
                RegionStats(0, 0, 0, 0, 0, 0, 0, 0), RegionCostModel())
            else RegionAnalyzer(program, requireNotNull(dependencies)).analyze(plan)
            plan.profile?.measure(::analyze) ?: analyze()
        }
        return program.copy(stats=stats, implementations=aliases, fieldReaders=readers, genericSummaries=summaries,
            specializationRegions = regions,
            regionSelection = program.dependencyPlan?.regions?.selection,
            logicalFunctions=logicals, dependencyPlan=null, genericDependencies=dependencies,
            specializationDiagnostics=diagnostics)
    }
}
