package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function

fun Program.describeAnalysis(): String = buildString {
    genericSummaries.forEach { item ->
        append("generic ${item.declaration.name} instances=${item.instances}")
        item.implementations?.let { append(" implementations=$it") }
        item.storage?.let { append(" storage=${it.minSize}..${it.maxSize}") }
        item.ranges.forEach { (name, r) ->
            append(" $name[size=${r.minSize}..${r.maxSize} align=${r.minAlign}..${r.maxAlign}]")
        }
        item.layouts?.let { append(" layouts=$it") }
        appendLine()
    }
    appendLine(stats)
    if (instantiations.signatures > 0) {
        appendLine("generic IR signatures=${instantiations.signatures} bodies=${instantiations.bodies} " +
            "avoided=${instantiations.avoided} conservative=${instantiations.conservative}")
        implementations.forEach { (logical, physical) -> appendLine("$logical shared implementation $physical") }
    }
    genericDependencies?.let { appendDependencies(it) }
    regionSelection?.let { selection ->
        val mode = if (selection.demand) "demand" else "full"
        appendLine("region selection mode=$mode templates=${selection.templates} analyzed=${selection.analyzed} skipped=${selection.skipped.size}")
        for (item in selection.skipped) {
            val name = genericDependencies?.declarations?.get(item.template)?.template?.declaration?.name
            appendLine("  skipped #${item.template} $name ${item.reason} maxOps=${item.maxOperations}")
        }
    }
    specializationRegions?.let { appendRegions(it) }
    extractedRegions?.let { regions ->
        appendLine("partial specialization helpers=${regions.size}")
        for (region in regions) {
            val callers = functions.count { region.symbol in it.calls }
            appendLine("  extracted ${region.template}.${region.region} ${region.kind} ${region.symbol} " +
                "${region.input} -> ${region.output} callers=$callers @ ${region.source}")
        }
    }
    val traces = escapeTraces()
    functions.forEach { fn ->
        appendLine("${fn.symbol}: ${effects.getValue(fn.symbol).describe()} stack=${fn.stackSlots} temporary=${fn.temporary}")
        fieldReaders[fn.symbol]?.let { appendLine("  shared scalar read @$it") }
        if (fn.constraints.isNotEmpty() || fn.requiresNonGc.isNotEmpty() ||
            fn.requiresNonShared.isNotEmpty() || fn.requiresNonRoot.isNotEmpty()) {
            append("  constraints=${fn.constraints.map { it.kind.annotation }} requiresNonGc=${fn.requiresNonGc}")
            appendLine(" requiresNonShared=${fn.requiresNonShared} requiresNonRoot=${fn.requiresNonRoot}")
        }
        traces[fn.symbol]?.let { trace -> appendLine("  via ${trace.render()}") }
        for (task in fn.tasks) {
            appendLine("  task ${task.handle} phases=${task.phases.size} " +
                "captures=${task.captures.map { it.name }} spills=${task.spilled.map { it.name }}")
        }
    }
}.trimEnd()

/** Monotone work list. Revisit every caller (including virtual and recursive
 * callers) whose callee acquired new information. No fixed depth cutoff. */
internal class EffectAnalyzer(val program: Program) {
    // Save storage provenance for allocation and shared access checks. Use
    // identity so syntactically equal expressions in different regions stay distinct.
    val backing = java.util.IdentityHashMap<Expression, BackingStores>()
    val functions = program.functions.associateBy { it.symbol }
    val results = functions.mapValuesTo(linkedMapOf()) { (_, fn) ->
        val zig = fn.zigImport
        val transfers = zig?.transfers
        if (zig != null && transfers != null) {
            Effects(
                escape = Escape.READ_ONLY, maySuspend = true,
                reads = transfers.reads, writes = transfers.writes,
                stores = transfers.stores.mapTo(linkedSetOf()) { (from, to) -> Store(from, to) },
                returns = if (zig.copiesResult) emptySet() else transfers.retained,
                retainedByResult = if (zig.copiesResult) transfers.retained else emptySet(),
                freshResult = zig.copiesResult,
                resultScopes = if (zig.copiesResult) setOf(AllocationOrigin.CURRENT) else emptySet(),
            )
        } else if (zig != null && zig.hasStorage) {
            // Borrowed arguments are live only during the call. Array and text
            // results are fresh copies. A checked pointer return keeps its owner.
            Effects(
                escape = if (zig.bundled) Escape.NONE else Escape.READ_ONLY,
                reads = zig.parameters.indices.filterTo(linkedSetOf()) { zig.parameters[it].carriesStorage },
                writes = zig.parameters.indices.filterTo(linkedSetOf()) { zig.parameters[it].writable },
                returns = zig.aliases.toSet(), freshResult = zig.copiesResult,
                resultScopes = if (zig.copiesResult) setOf(AllocationOrigin.CURRENT) else emptySet(),
                maySuspend = !zig.bundled,
            )
        } else if (!fn.linkage.imported) Effects() else {
            val pointers = fn.parameters.indices.filter { fn.parameters[it].type is RefType || fn.parameters[it].cBuffer }.toSet()
            val writes = pointers.filterNot { fn.parameters[it].readOnly }.toSet()
            when {
                fn.isolated -> Effects(reads = pointers, writes = writes)
                fn.noEscape -> Effects(escape = Escape.READ_ONLY, reads = pointers, writes = writes, maySuspend = true)
                else -> Effects(escape = Escape.READ_WRITE, reads = pointers, writes = writes, publishes = pointers,
                    mayShare = true, maySuspend = true, unknown = true)
            }
        }
    }

    fun analyze(): Program {
        val callers = mutableMapOf<String, MutableSet<Function>>()
        for (fn in program.functions) for (callee in fn.calls) callers.getOrPut(callee) { linkedSetOf() }.add(fn)
        val queue = ArrayDeque(program.functions.filterNot { it.linkage.imported })
        val pending = queue.mapTo(mutableSetOf()) { it.symbol }
        while (queue.isNotEmpty()) {
            val fn = queue.removeFirst()
            pending.remove(fn.symbol)
            val current = Flow(this, fn).solve()
            if (results[fn.symbol] != current) {
                results[fn.symbol] = current
                for (caller in callers[fn.symbol].orEmpty()) if (pending.add(caller.symbol)) queue.addLast(caller)
            }
        }
        val lowered = program.functions.map { fn ->
            if (results.getValue(fn.symbol).promoted.isEmpty()) fn else fn.copy(allocates = true)
        }
        return FunctionConstraints(program.copy(functions = lowered, effects = results), backing).run()
    }
}

private sealed interface Origin
private data class Parameter(val index: Int) : Origin
private data class Local(val slot: Slot) : Origin
private data class Fresh(val id: Int, val scope: AllocationOrigin) : Origin
private typealias Origins = Set<Origin>

/** Flow-insensitive union at branches/loops deliberately retains both possible
 * owners. A local address can survive a return only in caller-owned storage. */
private class Flow(val analysis: EffectAnalyzer, val fn: Function) {
    private val env = mutableMapOf<Slot, MutableSet<Origin>>()
    private val aliases = mutableMapOf<Slot, Slot>()
    // Keep object identity separate from its outgoing edges. Assigning
    // parent.child must never mark child itself as a write destination.
    private val ids = java.util.IdentityHashMap<Expression, Int>()
    private val edges = mutableMapOf<Origin, MutableSet<Origin>>()
    private val views = mutableSetOf<Origin>()
    private var returnsView = false
    private val releases = sortedSetOf<Int>()
    private val replaces = sortedSetOf<Int>()
    private var failures = mutableSetOf<Origin>()
    private val retainedByResult = sortedSetOf<Int>()
    private val retainedScopes = linkedSetOf<AllocationOrigin>()
    private val allocationStores = linkedSetOf<AllocationStore>()

    private fun reachable(roots: Origins, viewsOnly: Boolean = false): Origins {
        if (roots.isEmpty() || edges.isEmpty() || viewsOnly && views.isEmpty()) return roots
        val seen = roots.toMutableSet()
        val pending = ArrayDeque(roots)
        while (pending.isNotEmpty()) {
            val owner = pending.removeFirst()
            if (viewsOnly && owner !in views) continue
            for (child in edges[owner].orEmpty()) if (seen.add(child)) pending.addLast(child)
        }
        return seen
    }

    private fun retain(owner: Origin, children: Origins) {
        if (children.isNotEmpty() && edges.getOrPut(owner) { mutableSetOf() }.addAll(children)) changed = true
    }

    private fun fresh(node: Expression, children: Origins = emptySet(), domain: AllocationOrigin = scope,
                      view: Boolean = false): Fresh {
        val owner = Fresh(ids.getOrPut(node) { ids.size }, domain)
        if (view && views.add(owner)) changed = true
        retain(owner, children)
        return owner
    }

    private val lifetime = mutableMapOf<Slot, Int>()
    private var lexicalDepth = 0

    private inline fun <T> nested(block: () -> T): T {
        lexicalDepth++
        return try { block() } finally { lexicalDepth-- }
    }

    private fun outlive(values: Origins, destinationDepth: Int) {
        for (origin in reachable(values)) {
            if (origin is Local && lifetime.getOrDefault(origin.slot, 0) > destinationDepth) {
                origin.slot.promoted = true
                promoted.add(origin.slot.name)
            }
        }
    }
    private val reads = sortedSetOf<Int>()
    private val writes = sortedSetOf<Int>()
    private val returns = sortedSetOf<Int>()
    private val publishes = sortedSetOf<Int>()
    private val stores = linkedSetOf<Store>()
    private val promoted = sortedSetOf<String>()
    private var escape = Escape.NONE
    private val resultScopes = linkedSetOf<AllocationOrigin>()
    private var scope = AllocationOrigin.CURRENT
    private fun contextual(origin: AllocationOrigin) = if (origin == AllocationOrigin.CURRENT) scope else origin
    private var shared = false
    private var suspend = false
    private var unknown = false
    private var changed = false

    fun solve(): Effects {
        fn.parameters.forEachIndexed { index, slot ->
            if (slot.type.tracked() || slot.receiver) env[slot] = mutableSetOf(Parameter(index))
        }
        do {
            changed = false
            visit(fn.body)
        } while (changed)
        return Effects(escape, reads, writes, returns, publishes, stores, resultScopes.isNotEmpty(), shared,
            suspend, unknown, promoted, resultScopes, retainedByResult, allocationStores, releases,
            parameters(reachable(failures)).toSortedSet(),
            reachable(failures).filterIsInstance<Fresh>().mapTo(linkedSetOf()) { it.scope }, replaces,
            retainedScopes = retainedScopes, returnsView = returnsView)
    }

    private fun bind(slot: Slot, values: Origins) {
        outlive(values, lifetime.getOrDefault(slot, 0))
        if (values.isNotEmpty() && env.getOrPut(slot) { mutableSetOf() }.addAll(values)) changed = true
    }

    private fun parameters(origins: Origins) = origins.filterIsInstance<Parameter>().map { it.index }

    private fun transfer(values: Origins, returned: Boolean) {
        if (returned && values.any { it in views }) returnsView = true
        for (origin in reachable(values)) when (origin) {
            is Parameter -> when {
                !returned -> publishes.add(origin.index)
                origin in values -> returns.add(origin.index)
                else -> retainedByResult.add(origin.index)
            }
            is Local -> {
                val slot = origin.slot
                slot.promoted = true
                promoted.add(slot.name)
                if (returned) resultScopes.add(scope)
            }
            is Fresh -> if (returned) {
                if (origin in values || origin.scope == AllocationOrigin.ATTACHED) resultScopes.add(origin.scope)
                else retainedScopes.add(origin.scope)
            }
        }
    }

    private fun store(destination: Origins, values: Origins) {
        val outer = parameters(destination)
        writes += outer
        val stored = reachable(values)
        for (to in outer) {
            for (from in parameters(stored)) stores.add(Store(from, to))
            for (value in stored.filterIsInstance<Fresh>()) allocationStores.add(AllocationStore(to, value.scope))
        }
        for (owner in destination) {
            retain(owner, values)
            if (owner is Local) bind(owner.slot, values)
        }
        if (outer.isNotEmpty() || destination.any { it is Fresh }) {
            transfer(stored.filterIsInstance<Local>().toSet(), false)
        }
    }

    private fun visit(body: List<Statement>) = body.forEach(::visit)

    private fun visit(statement: Statement) {
        when (statement) {
            is StartTask -> {
                suspend = true
                statement.plan.phases.forEach(::visit)
                expression(statement.plan.result)
                visit(statement.plan.cleanup)
            }
            is Let -> {
                lifetime[statement.slot] = lexicalDepth
                val input = statement.initializer as? Read
                if (input != null && !statement.slot.mutable) aliases[statement.slot] = aliases[input.slot] ?: input.slot
                statement.initializer?.let { bind(statement.slot, expression(it)) }
            }
            is Assign -> bind(statement.slot, expression(statement.value))
            is Evaluate -> expression(statement.value)
            is SetField -> {
                val owner = if (statement.receiver.type.byReference) expression(statement.receiver) else storage(statement.receiver)
                val values = expression(statement.value)
                store(owner, values)
                if (!statement.receiver.type.byReference) statement.receiver.rootSlot()?.let { bind(it, values) }
            }
            is SetRef -> {
                val owner = expression(statement.reference)
                if (((statement.reference.type as RefType).value as? RecordType)?.identity == true) {
                    replaces += parameters(owner)
                }
                store(owner, expression(statement.value))
            }
            is Return -> transfer(expression(statement.value), true)
            is Branch -> statement.arms.forEach { (condition, body) -> expression(condition); nested { visit(body) } }
            is Loop -> { expression(statement.condition); nested { visit(statement.body) } }
            is IntRangeLoop -> {
                expression(statement.first)
                expression(statement.last)
                nested {
                    lifetime[statement.slot] = lexicalDepth
                    visit(statement.body)
                }
            }
            is Jump -> Unit
        }
    }

    /** Keep access to an object distinct from access through a projection.
     * In particular, a list's backing store is independent of its elements. */
    private fun rememberBacking(value: Expression, origins: Origins) {
        val list = value.type as? SequenceType
        fun convert(candidates: Origins, nested: Boolean) = candidates.mapTo(linkedSetOf()) { owner ->
            when (owner) {
                is Parameter -> {
                    val slot = fn.parameters[owner.index]
                    val parameter = slot.type as? SequenceType
                    val direct = !nested && (value is Read && (aliases[value.slot] ?: value.slot) == slot ||
                        parameter != null && parameter.element == list?.element)
                    AllocationEffect(if (direct) AllocationKind.PARAMETER else AllocationKind.CONTENTS, owner.index)
                }
                is Fresh -> AllocationEffect(when (owner.scope) {
                    AllocationOrigin.CURRENT -> AllocationKind.CURRENT
                    AllocationOrigin.LOCAL -> AllocationKind.LOCAL
                    AllocationOrigin.GLOBAL -> AllocationKind.GLOBAL
                    AllocationOrigin.REGION -> AllocationKind.REGION
                    AllocationOrigin.MANUAL, AllocationOrigin.ATTACHED -> AllocationKind.MANUAL
                })
                is Local -> AllocationEffect(if (owner.slot.promoted) AllocationKind.CURRENT else AllocationKind.LOCAL)
            }
        }
        val direct = when ((value.type as? RefType)?.kind) {
            RefKind.GLOBAL -> setOf(AllocationEffect(AllocationKind.GLOBAL))
            RefKind.SELF_HOST -> setOf(AllocationEffect(AllocationKind.MANUAL))
            RefKind.ARENA -> setOf(AllocationEffect(AllocationKind.REGION))
            else -> convert(reachable(origins, viewsOnly = true), nested = false)
        }
        val contents = if (list != null && !list.element.tracked()) direct
            else convert(reachable(origins), nested = true) + direct.filter { it.parameter == null }
        analysis.backing[value] = BackingStores(direct, contents)
    }

    private fun invoke(site: Expression, symbol: String, args: List<Expression>, origins: List<Origins>, at: SourceSpan): Origins {
        val effect = analysis.results.getValue(symbol)
        val target = analysis.functions.getValue(symbol)
        escape = maxOf(escape, effect.escape)
        shared = shared || effect.mayShare
        suspend = suspend || effect.maySuspend
        unknown = unknown || effect.unknown
        for (i in effect.reads) reads += parameters(origins[i])
        for (i in effect.releases) releases += parameters(origins[i])
        for (i in effect.replaces) replaces += parameters(origins[i])
        effect.failureParameters.forEach { failures += origins[it] }
        effect.failureScopes.forEach { failures += fresh(site, domain = contextual(it)) }
        for (i in effect.writes) {
            if (args[i].restricted()) throw CompilationError(Diagnostic(
                Stage.IR, "read-only view reaches write in $symbol via parameter $i", at, related = listOf(target.location),
            ))
            writes += parameters(origins[i])
        }
        if (target.member && target.parameters.first().written && args.first().type is RecordType) {
            val self = args.first()
            if (!self.writable()) throw CompilationError(Diagnostic(
                Stage.IR, "method $symbol requires a mutable value location", at, related = listOf(target.location),
            ))
            self.rootSlot()?.written = true
        }
        effect.stores.forEach { store(origins[it.destination], origins[it.source]) }
        effect.allocationStores.forEach { store(origins[it.destination], setOf(fresh(site, domain = contextual(it.scope)))) }
        effect.publishes.forEach { transfer(origins[it], false) }
        val result = effect.returns.flatMapTo(mutableSetOf()) {
            // A projection such as getChild(box) may even have the same
            // declared type as its owner. Keep the reachable domains.
            if (site.type.tracked() && (it in effect.reads || args[it].type != site.type)) {
                reachable(origins[it])
            } else origins[it]
        }
        val captures = effect.retainedByResult.flatMapTo(mutableSetOf()) {
            if (target.zigImport?.transfers != null) reachable(origins[it]) else origins[it]
        }
        effect.retainedScopes.forEach { captures += fresh(site, domain = contextual(it)) }
        if (effect.resultScopes.isEmpty()) result.addAll(captures)
        effect.resultScopes.forEach { result.add(fresh(site, captures, contextual(it), view = effect.returnsView)) }
        return result
    }

    // Taking a field's address depends on the lifetime of its owner, even
    // when reading that field as a scalar would carry no reference at all.
    private fun storage(place: Expression): Origins = when (place) {
        is Read -> place.slot.alias?.let(::storage) ?: (env[place.slot].orEmpty() + Local(place.slot))
        is GetField -> if (place.receiver.type.byReference) expression(place.receiver) else storage(place.receiver)
        is Deref -> expression(place.reference).also { reads += parameters(it) }
        is SequenceCall -> {
            val owner = expression(place.args.first())
            place.args.drop(1).forEach { expression(it) }
            reads += parameters(owner)
            owner
        }
        else -> expression(place)
    }

    private fun expression(value: Expression): Origins {
        val origins: Origins = when (value) {
            is ParallelInt -> {
                expression(value.count)
                value.captures.forEach { expression(it) }
                suspend = true
                escape = Escape.READ_WRITE
                shared = shared || analysis.results.getValue(value.symbol).mayShare
                setOf(fresh(value, domain = AllocationOrigin.LOCAL))
            }
            is Synchronized -> {
                suspend = true
                val target = expression(value.lock)
                reads += parameters(target)
                store(target, emptySet())
                expression(value.body)
            }
            is AtomicAccess -> {
                val owner = expression(value.receiver)
                value.operands.forEach { expression(it) }
                if (value.op != AtomicOp.STORE) reads += parameters(owner)
                if (value.op != AtomicOp.LOAD) store(owner, emptySet())
                emptySet()
            }
            is StepTask -> { suspend = true; emptySet() }
            NullRef, is EmptyBox -> emptySet()
            is MakeOptional -> value.value?.let(::expression).orEmpty()
            is RequirePresent -> expression(value.value)
            is Shared -> {
                shared = true
                suspend = true
                escape = maxOf(escape, if (value.op.changesRoots) Escape.READ_WRITE else Escape.READ_ONLY)
                value.argument?.let { val args = expression(it); if (value.op == SharedOp.ROOT || value.op == SharedOp.WEAK) transfer(args, false) }
                if (value.type.tracked()) setOf(fresh(value, domain = AllocationOrigin.GLOBAL)) else emptySet()
            }
            is LocalGc -> { suspend = true; emptySet() }
            is Read -> env[value.slot].orEmpty()
            is IntTable, is IntegerLiteral, is BooleanLiteral, is Literal, UnitValue -> emptySet()
            is ReadLine -> {
                escape = Escape.READ_WRITE
                suspend = true
                setOf(fresh(value))
            }
            is Print -> {
                expression(value.text)
                escape = Escape.READ_WRITE
                suspend = true
                emptySet()
            }
            is MonotonicNanos -> { escape = maxOf(escape, Escape.READ_ONLY); emptySet() }
            is TextCall -> {
                value.args.forEach { reads += parameters(expression(it)) }
                if (value.op == TextOp.READ_UTF8) escape = maxOf(escape, Escape.READ_ONLY)
                if (value.op == TextOp.WRITE_UTF8) escape = Escape.READ_WRITE
                if (value.type.tracked()) setOf(fresh(value)) else emptySet()
            }
            is Try -> {
                val outer = failures
                failures = mutableSetOf()
                val normal = expression(value.body)
                val pending = failures
                failures = outer
                if (value.handlers.none { it.type == ThrowableTypes.throwable }) failures += pending
                val result = normal + value.handlers.flatMap {
                    bind(it.slot, pending)
                    expression(it.body)
                }
                visit(value.cleanup)
                result
            }
            is Raise -> expression(value.throwable).also { failures += it }
            is NewException -> {
                val message = value.message?.let(::expression).orEmpty()
                value.format?.values?.forEach { expression(it) }
                value.cause?.let { message + fresh(value, expression(it.value)) } ?: message
            }
            is ExceptionCause -> expression(value.throwable).also { reads += parameters(it) }
            is ExceptionView -> expression(value.throwable)
            is ExceptionName -> { expression(value.throwable); emptySet() }
            is ExceptionMessage -> expression(value.throwable).let {
                if (value.materializeAt == null) it else it + fresh(value)
            }
            is Region -> {
                value.buffer?.let { expression(it) }
                value.snapshot?.let {
                    val source = expression(it.source)
                    reads += parameters(reachable(source))
                    if (it.binding.type.tracked()) {
                        suspend = true
                        bind(it.binding, setOf(fresh(value, domain = AllocationOrigin.REGION)))
                    }
                }
                if (value.kind == RegionKind.GLOBAL) {
                    shared = true
                    escape = maxOf(escape, Escape.READ_ONLY)
                }
                if (value.kind != RegionKind.STRICT) suspend = true
                val parent = scope
                scope = when (value.kind) {
                    RegionKind.LOCAL -> AllocationOrigin.LOCAL
                    RegionKind.GLOBAL -> AllocationOrigin.GLOBAL
                    RegionKind.MANUAL -> AllocationOrigin.MANUAL
                    RegionKind.ARENA, RegionKind.STRICT -> AllocationOrigin.REGION
                }
                val body = expression(value.body)
                scope = parent
                value.result?.let { bind(it, body) }
                value.complete?.let(::expression) ?: body
            }
            is Manual -> {
                suspend = true
                val roots = expression(value.argument)
                if (value.op == ManualOp.FREE) releases += parameters(roots)
                when (value.op) {
                    ManualOp.FREE -> emptySet()
                    ManualOp.ATTACH -> setOf(fresh(value, domain = AllocationOrigin.ATTACHED))
                    ManualOp.ALLOC -> setOf(fresh(value, domain = AllocationOrigin.MANUAL))
                }
            }
            is Address -> {
                val roots = storage(value.storage)
                // An unaligned or interior pointer can also need an out-of-line descriptor.
                if (value.direct || value.storage is Deref) roots else roots + fresh(value)
            }
            is Deref -> expression(value.reference).also { reads += parameters(it) }
            is ReadOnly -> expression(value.reference)
            is GetField -> {
                val owner = expression(value.receiver)
                reads += parameters(owner)
                if (value.type.tracked()) reachable(owner) else emptySet()
            }
            is Construct -> {
                val inputs = value.values.flatMapTo(mutableSetOf(), ::expression)
                if (value.type.identity) setOf(fresh(value, inputs)) else inputs
            }
            is Copy -> {
                val receiver = expression(value.receiver)
                val values = value.values.filterNotNull().flatMapTo(mutableSetOf(), ::expression)
                if (value.values.any { it == null } && value.type.layout.scan.isNotEmpty()) values += reachable(receiver)
                if (value.type.identity) setOf(fresh(value, values)) else values
            }
            is ListView -> setOf(fresh(value, expression(value.original), view = true))
            is NewSequence -> {
                expression(value.size)
                val inputs = value.elements.orEmpty().flatMapTo(mutableSetOf(), ::expression)
                value.initializer?.let { initializer ->
                    nested {
                        value.index?.let { lifetime[it] = lexicalDepth }
                        inputs += expression(initializer)
                    }
                    outlive(inputs, lexicalDepth)
                }
                setOf(fresh(value, inputs))
            }
            is SequenceCall -> {
                val args = value.args.map(::expression)
                val receiver = args.first()
                reads += parameters(receiver)
                when (value.op) {
                    SequenceOp.SET, SequenceOp.ADD, SequenceOp.REPLACE -> {
                        store(receiver, args.last())
                        reachable(receiver)
                    }
                    SequenceOp.COPY -> {
                        val children = if ((value.type as SequenceType).element.tracked()) reachable(receiver) else emptySet()
                        setOf(fresh(value, children))
                    }
                    SequenceOp.REVERSE -> setOf(fresh(value, receiver, view = true))
                    else -> reachable(receiver)
                }
            }
            is Call -> {
                val callee = analysis.functions.getValue(value.symbol)
                val inputs = value.arguments.mapIndexed { i, arg ->
                    if (i == 0 && callee.member && callee.parameters.first().written) storage(arg) else expression(arg)
                }
                invoke(value, value.symbol, value.arguments, inputs, value.location)
            }
            is VirtualCall -> {
                val args = value.args.map(::expression)
                reads += parameters(args.first())
                value.targets.values.flatMapTo(mutableSetOf()) { invoke(value, it, value.args, args, value.location) }
            }
            is Pack -> expression(value.value).let { if (value.value.type.byReference) it else setOf(fresh(value, it)) }
            is Unpack -> expression(value.value).also { if (!value.provenReference) reads += parameters(it) }
            is TypeTest -> expression(value.value).also { if (value.readsHeader) reads += parameters(it) }
            is Hash -> expression(value.value).also { reads += parameters(it) }
            is Convert -> expression(value.value)
            is Unary -> expression(value.value)
            is MachineCall -> { value.args.forEach(::expression); emptySet() }
            is Projected -> {
                value.args.forEach(::expression)
                if (value.op == ZigOp.CLOSURE || value.op == ZigOp.INVOKE && value.args.first().type.zigClosure()) {
                    suspend = true
                    shared = true
                }
                emptySet()
            }
            is Equal -> (expression(value.left) + expression(value.right)).also {
                if (value.left.type is DynamicType && value.readsStorage(analysis.program)) reads += parameters(it)
            }
            is Binary -> expression(value.left) + expression(value.right)
            is Choice -> value.arms.flatMapTo(mutableSetOf()) { (condition, result) ->
                expression(condition)
                expression(result)
            }
            is Block -> nested { visit(value.statements); expression(value.value) }.also { outlive(it, lexicalDepth) }
            is Exit -> { visit(value.statement); emptySet() }
        }
        if (value.type.tracked()) rememberBacking(value, origins)
        return if (value.type.tracked() || value is Read && value.slot.receiver || value is Deref && value.type is RecordType) origins else emptySet()
    }
}
