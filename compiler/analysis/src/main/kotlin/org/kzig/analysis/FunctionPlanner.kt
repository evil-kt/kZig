package org.kzig.analysis

import org.kzig.ir.*

/** One compilation's layout and pre-body equivalence relation. There are no
 * expressions or lowered generic statements in the grouping key. */
class FunctionPlanner(private val defaultC: Boolean) {
    internal val layouts = LayoutPlanner()
    internal var summaries: List<GenericSummary> = emptyList()
        private set
    private val shapes = mutableMapOf<RecordType, Shape>()
    private data class Shape(
        val size: Int, val alignment: Int, val scan: List<Int>, val fields: List<Pair<Int, Any>>,
    )
    private object ObjectHandle
    internal fun shape(t: KType): Any = when {
        t !is RecordType -> t
        t.identity -> ObjectHandle
        t.enumeration -> t
        else -> recordShape(t)
    }
    internal fun recordShape(t: RecordType): Any = shapes.getOrPut(t) {
        val l = t.layout
        Shape(l.size, l.alignment, l.scan, l.physical.map { f -> l.offsets.getValue(f) to shape(f.type) })
    }

    private data class FieldRead(val scalar: Scalar, val offset: Int)

    private fun fieldRead(fn: LogicalFunction, path: List<String>): FieldRead? {
        val ref = fn.parameters.singleOrNull()?.type as? RefType ?: return null
        if (ref.nullable || ref.kind != RefKind.READ_ONLY) return null
        var owner = ref.value as? RecordType ?: return null
        if (owner.identity || owner.layout.scan.isNotEmpty()) return null
        val scalar = fn.result as? Scalar ?: return null
        val fields = mutableListOf<Field>()
        var type: KType = owner
        for (name in path) {
            val record = type as? RecordType ?: return null
            if (record.identity) return null
            val field = record.fields.singleOrNull { it.name == name } ?: return null
            fields += field
            type = field.type
        }
        if (type != scalar) return null
        val physical = owner.locate(fields)
        if (physical.projected) return null
        var offset = 0
        for (field in physical.fields) {
            offset += owner.layout.offsets.getValue(field)
            owner = field.type as? RecordType ?: owner
        }
        return FieldRead(scalar, offset)
    }

    private data class Key(
        val declaration: GenericDeclaration, val pinned: List<KType>,
        val abi: List<Any>, val read: FieldRead?,
    )

    private fun key(c: FunctionCandidate): Any {
        val fn = c.function
        val declaration = fn.declaration
        val pinned = declaration.parameters.indices.filterTo(sortedSetOf()) {
            declaration.parameters[it].policy == RepresentationPolicy.SPECIALIZED
        }
        val read = c.readPath?.let { fieldRead(fn, it) ?: return fn.symbol }
        if (read == null) for (site in c.dependencies.sites) {
            when (site.op) {
                DependencyOp.PARAMETER, DependencyOp.RESULT -> Unit
                // A concrete target, cast or box can distinguish nominal types.
                // Pin only the contributing arguments, not unrelated formals.
                DependencyOp.METHOD, DependencyOp.TYPE_TEST, DependencyOp.BOX ->
                    pinned.addAll(site.subject.parameters)
                else -> return fn.symbol
            }
        }
        if (pinned.size == declaration.parameters.size) return fn.symbol
        val abi = if (read != null) emptyList() else fn.parameters.map { shape(it.type) } + shape(fn.result)
        return Key(declaration, pinned.map { fn.arguments[it] }, abi, read)
    }

    private var ordered = emptyList<RecordType>()
    fun plan(records: List<RecordType>, candidates: List<FunctionCandidate>, uses: List<GenericUse>?): FunctionGroups {
        // Opaque singleton bodies (e.g. expanded SDK callbacks) can discover
        // additional storage. No group is committed until their queue is empty.
        if (records.size != ordered.size) {
            ordered = layouts.plan(records, defaultC, deferBounds = true)
            shapes.clear()
        }
        if (uses == null) return FunctionGroups(ordered, emptyMap())
        layouts.validateBounds()
        summaries = layouts.validateArguments(uses)
        if (candidates.size < 2) return FunctionGroups(ordered, emptyMap())
        val keys = candidates.associate { it.function.symbol to key(it) }
        fun partition(fingerprint: (FunctionCandidate) -> Any): Map<String, String> {
            val ids = mutableMapOf<Any, String>()
            return candidates.associate { c ->
                val symbol = c.function.symbol
                symbol to ids.getOrPut(fingerprint(c)) { symbol }
            }
        }
        var groups = partition { keys.getValue(it.function.symbol) }
        // Monotone partition refinement, including mutually recursive calls.
        // A singleton or external target is always compared by its exact symbol.
        if (groups.all { it.key == it.value }) return FunctionGroups(ordered, emptyMap())
        val hasEdges = candidates.any { it.targets.isNotEmpty() }
        while (hasEdges) {
            val refined = partition { c ->
                val group = groups.getValue(c.function.symbol)
                if (c.targets.isEmpty()) group else group to c.targets.map { groups[it] ?: it }
            }
            if (refined == groups) break
            groups = refined
        }
        val readers = mutableMapOf<String, Int>()
        for (candidate in candidates) {
            val fn = candidate.function
            val target = groups.getValue(fn.symbol)
            fn.bind(target)
            if (target != fn.symbol) (keys[fn.symbol] as? Key)?.read?.let { readers[target] = it.offset }
        }
        return FunctionGroups(ordered, readers)
    }
}
