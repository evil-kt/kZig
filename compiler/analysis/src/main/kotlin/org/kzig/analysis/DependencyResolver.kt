package org.kzig.analysis

import org.kzig.ir.*
import org.kzig.ir.DependencyFlag as Flag
import org.kzig.ir.DependencyOp.*
import org.kzig.ir.Function

internal fun StringBuilder.appendDependencies(report: GenericDependencies) {
    appendLine(report.stats)
    for ((t, parameters) in report.declarations) {
        appendLine("dependencies #${t.id} ${t.declaration.name} sites=${t.sites.size} calls=${t.calls.size}")
        for (p in parameters) appendLine("  ${p.name} direct=${Flag.describe(p.direct)} " +
            "composite=${Flag.describe(p.composite)} forwarded=${Flag.describe(p.forwarded)}")
        for ((i, s) in t.sites.withIndex()) {
            val name = s.member?.let { ".$it" }.orEmpty()
            appendLine("  [$i] ${s.op} ${s.subject.type}$name ${Flag.describe(s.mask)} @ ${s.at}")
        }
        for ((i, edge) in t.calls.withIndex()) {
            val to = report.declarations[edge.callee].template.declaration
            val bindings = edge.arguments.mapIndexed { j, arg -> "${to.parameters[j].name}=${arg.type}" }
            appendLine("  call[$i] #${edge.callee} ${to.name}${bindings.joinToString(",", "<", ">")} @ ${edge.at}")
        }
    }
    for (r in report.resolutions) {
        val facts = r.facts.mapIndexed { i, id -> "[$i] ${report.facts[id]}" }
        appendLine("  resolved #${r.template} ${r.symbol} -> ${r.implementation} ${facts.joinToString()} calls=${r.targets}")
    }
}

/** L1 summaries are per declaration. Propagate only masks through call edges.
 * Never inline the callee's sites or substitute growing type trees into cycles. */
private fun DependencyPlan.summaries(): List<TemplateDependencies> {
    class Masks(n: Int) {
        val direct = IntArray(n)
        val composite = IntArray(n)
        val forwarded = IntArray(n)
        fun mask(i: Int) = direct[i] or composite[i] or forwarded[i]
    }
    val masks = templates.map { Masks(it.declaration.parameters.size) }
    val callers = List(templates.size) { mutableListOf<Pair<Int, DependencyCall>>() }
    val pending = ArrayDeque<Int>()
    val queued = BooleanArray(templates.size)
    fun schedule(id: Int) {
        if (queued[id]) return
        queued[id] = true
        pending.addLast(id)
    }
    for (template in templates) {
        val m = masks[template.id]
        for (site in template.sites) {
            val flags = if (site.subject.direct == null) m.composite else m.direct
            for (index in site.subject.parameters) flags[index] = flags[index] or site.mask
        }
        for (edge in template.calls) callers[edge.callee].add(template.id to edge)
        if (template.sites.isNotEmpty()) schedule(template.id)
    }
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        queued[id] = false
        for ((caller, edge) in callers[id]) {
            val m = masks[caller]
            edge.arguments.forEachIndexed { i, argument ->
                val bits = masks[id].mask(i)
                for (p in argument.parameters) {
                    val old = m.mask(p)
                    m.forwarded[p] = m.forwarded[p] or bits
                    if (m.mask(p) != old) schedule(caller)
                }
            }
        }
    }
    return templates.map { t ->
        val m = masks[t.id]
        TemplateDependencies(t, t.declaration.parameters.mapIndexed { i, p ->
            ParameterDependency(p.name, m.direct[i], m.composite[i], m.forwarded[i])
        })
    }
}

/** Render evidence for the physical partition. These strings are diagnostic
 * only. The planner operates on symbols, types and resolved offsets. */
internal class DependencyResolver(
    private val program: Program,
    private val planner: LayoutPlanner,
    private val groups: Map<String, String>,
    private val shape: (KType) -> Any,
) {
    private val shapes = mutableMapOf<Any, Int>()
    private val representations = mutableMapOf<KType, String>()
    private val fields = mutableMapOf<Pair<RecordType, List<Field>>, String>()
    private val facts = linkedMapOf<String, Int>()
    private var hits = 0
    private var misses = 0

    private inline fun <K> cached(cache: MutableMap<K, String>, key: K, compute: () -> String): String {
        cache[key]?.let { hits++; return it }
        misses++
        return compute().also { cache[key] = it }
    }

    private fun representation(t: KType): String = cached(representations, t) {
        when (t) {
            is RecordType -> when {
                t.identity -> "object-ref"
                t.enumeration -> "enum(${t.qualifiedName})"
                else -> {
                    val id = shapes.getOrPut(shape(t)) { shapes.size }
                    "layout#$id(size=${t.layout.size},align=${t.layout.alignment},scan=${t.layout.scan})"
                }
            }
            is RefType -> "ref(${t.kind},nullable=${t.nullable})"
            is SequenceType -> "sequence(${t.kind})"
            is OptionalType -> "optional(${representation(t.payload)})"
            is DynamicType -> "dynamic-ref"
            else -> t.name
        }
    }

    private fun field(value: GetField): String {
        val loc = value.fieldLocation() ?: return "unknown"
        val root = loc.root.type as? RecordType ?: return "unknown"
        return cached(fields, root to loc.path) {
            var owner = root
            var offset = 0
            val physical = loc.physical
            for (stored in physical.fields) {
                offset += owner.layout.offsets.getValue(stored)
                owner = stored.type as? RecordType ?: owner
            }
            if (!physical.projected) "offset=$offset type=${representation(value.type)}"
            else {
                val prefix = physical.prefix
                val leaves = physical.host.layout.physical.filter { it.path.take(prefix.size) == prefix }
                "projection=" + leaves.joinToString { "${it.name}@${offset + physical.host.layout.offsets.getValue(it)}" }
            }
        }
    }

    private fun storage(type: KType?, stride: Boolean): String {
        val t = if (type is SequenceType) type.element else type
        if (t == null || t is ExceptionType || t is OptionalType && t.payload is ExceptionType) return "unknown"
        val size = planner.size(t)
        val bytes = if (stride) "stride=$size" else "size=$size"
        return "$bytes align=${planner.alignment(t)} type=${representation(t)}"
    }

    private fun fact(s: DependencySite, fn: Function, input: Expression?): String {
        val expr = when (input) {
            is Block -> input.value
            is Unpack -> input.value
            else -> input
        }
        val arg = s.subject.direct?.let { fn.genericArguments.getOrNull(it) }
        return when (s.op) {
            PARAMETER -> representation(fn.parameters[s.slot!!].type)
            RESULT -> representation(fn.result)
            FIELD -> (expr as? GetField)?.let(::field) ?: "unknown"
            METHOD -> when (expr) {
                is Call -> "target=${groups[expr.symbol] ?: expr.symbol}"
                is VirtualCall -> "virtual=${s.member}"
                is Equal -> if (expr.byIdentity) "reference-equality" else "equals=${expr.left.type.describeType()}"
                is Binary -> "operator=${expr.op}"
                is Hash -> "hash=${expr.value.type.describeType()}"
                is BooleanLiteral -> "constant=${expr.value}"
                else -> "unknown"
            }
            BOX -> {
                val t = (expr as? Pack)?.value?.type ?: arg
                when {
                    t == null -> "unknown"
                    t.byReference || t is DynamicType -> "reuse-handle"
                    else -> "box=${t.describeType()}"
                }
            }
            TYPE_TEST -> (expr as? TypeTest)?.target?.let { "test=${it.describeType()}" }
                ?: arg?.let { "identity=${it.describeType()}" } ?: "unknown"
            STORAGE -> storage(expr?.type, s.mask and Flag.STRIDE != 0)
            ACCESS -> when (expr) {
                is SequenceCall -> {
                    val sequence = expr.args.firstOrNull()?.type as? SequenceType
                    if (sequence != null && expr.op == SequenceOp.STRIDE && sequence.element !is ExceptionType)
                        "stride=${planner.size(sequence.element)}"
                    else storage(sequence, true)
                }
                is Deref -> representation(expr.reference.type)
                else -> "unknown"
            }
            OTHER -> "unknown"
        }
    }

    fun resolve(plan: DependencyPlan, detailed: Boolean): GenericDependencies {
        val summaries = plan.summaries()
        val byDeclaration = plan.templates.associateBy { it.declaration }
        val multiple = program.genericSummaries.filter { it.instances > 1 }.mapTo(mutableSetOf()) { it.declaration }
        val resolved = mutableListOf<ResolvedDependencies>()
        for (logical in program.logicalFunctions.distinctBy { it.symbol }) {
            val fn = program.bySymbol[logical.implementation] ?: continue
            val declaration = logical.declaration
            val inputs = plan.bindings[fn.symbol]
            val t = byDeclaration[declaration] ?: continue
            if (!detailed && t.declaration !in multiple) continue
            val ids = t.sites.mapIndexed { index, site ->
                val value = fact(site, fn, inputs?.operations?.get(index))
                facts.getOrPut(value) { facts.size }
            }
            val targets = t.calls.mapIndexed { i, edge ->
                val symbol = inputs?.targets?.get(i)
                when {
                    symbol != null -> groups[symbol] ?: symbol
                    plan.templates[edge.callee].expanded -> "inline"
                    else -> "unknown"
                }
            }
            resolved += ResolvedDependencies(t.id, logical.symbol, fn.symbol, ids, targets)
        }
        val stats = DependencyStats(summaries.size, summaries.sumOf { it.parameters.size },
            plan.templates.sumOf { it.sites.size }, plan.templates.sumOf { it.calls.size },
            resolved.size, facts.size, hits, misses)
        return GenericDependencies(summaries, resolved, facts.keys.toList(), stats)
    }
}
