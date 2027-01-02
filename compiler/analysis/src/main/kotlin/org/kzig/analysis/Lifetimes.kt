package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function

private enum class Space { CALLER, LOCAL, GLOBAL, REGION, SELF, ATTACHED }
private data class Owner(val depth: Int, val space: Space, val source: SourceSpan) {
    val manual get() = space == Space.SELF || space == Space.ATTACHED
}
private typealias Roots = Set<Owner>

/** Static region checks run after the interprocedural summaries have converged.
 * A shallow value copy preserves every reference it contains. */
internal class Lifetimes(private val program: Program) {
    private val targets = program.functions.associateBy { it.symbol }
    // Include ordinary helpers and all closed-world virtual call targets.
    // Marking a group start transitively also catches recursive fan-out.
    private val startsWorkers = buildSet {
        val callers = mutableMapOf<String, MutableList<Function>>()
        for (fn in program.functions) for (callee in fn.calls) callers.getOrPut(callee) { mutableListOf() }.add(fn)
        val todo = ArrayDeque(program.functions.filter { it.worker })
        while (todo.isNotEmpty()) {
            val child = todo.removeFirst()
            for (parent in callers[child.symbol].orEmpty()) {
                if (parent.worker) throw CompilationError(Diagnostic(Stage.IR,
                    "worker groups cannot be nested via ${child.sourceName}", parent.location, related = listOf(child.location)))
                if (add(parent.symbol)) todo.addLast(parent)
            }
        }
    }
    fun check() {
        val exports = program.kotlinEntries
        for (fn in program.functions) {
            Checker(fn, sharedEntry = fn.persistentCallback).check()
            // A Kotlin function can also be reached normally, with a private
            // allocator. Validate the second calling context independently.
            if (fn.symbol in exports && (fn.hasZigHandles() || fn.symbol in program.allocatorArguments)) Checker(fn, sharedEntry = true).check()
        }
    }

    private inner class Checker(private val fn: Function, private val sharedEntry: Boolean) {
        private val locations = mutableMapOf<Slot, Owner>()
        private val contents = mutableMapOf<Slot, Roots>()
        private val edges = mutableMapOf<Owner, MutableSet<Owner>>()
        private val released = mutableSetOf<Owner>()
        private var failures = mutableSetOf<Owner>()
        private var depth = 0
        private val monitors = ArrayDeque<Roots>()
        private val expansion = ArrayDeque<SourceSpan>()
        private var cleanupDepth = 0
        private var returning: MutableSet<Owner>? = null
        private var loopDepth = 0
        private var strict = false
        private var allocation = if (sharedEntry) Space.GLOBAL else Space.CALLER
        private var region: SourceSpan? = null
        private var site = fn.location

        fun check() {
            for (slot in fn.parameters + fn.captures) {
                val owner = when ((slot.type as? RefType)?.kind) {
                    RefKind.SELF_HOST -> if (fn.linkage == Linkage.EXPORT) Space.ATTACHED else Space.SELF
                    RefKind.GLOBAL -> Space.GLOBAL
                    else -> if (sharedEntry) Space.GLOBAL else Space.CALLER
                }
                val source = slot.source ?: fn.location
                locations[slot] = Owner(0, if (sharedEntry && slot in fn.captures) Space.GLOBAL else Space.CALLER, source)
                contents[slot] = if (slot.type.tracked()) setOf(Owner(0, owner, source)) else emptySet()
            }
            visit(fn.body)
        }

        private fun fail(message: String, at: SourceSpan, roots: Roots = emptySet(), path: List<SourceSpan> = emptyList()): Nothing {
            val related = (roots.map { it.source } + path + listOfNotNull(region) + expansion).distinct().filter { it != at }
            throw CompilationError(Diagnostic(Stage.IR, message, at, related = related))
        }

        private fun closure(roots: Roots): Roots {
            if (edges.isEmpty()) return roots
            val all = roots.toMutableSet()
            val queue = ArrayDeque(roots)
            while (queue.isNotEmpty()) {
                for (child in edges[queue.removeFirst()].orEmpty()) if (all.add(child)) queue.addLast(child)
            }
            return all
        }

        private fun read(roots: Roots, at: SourceSpan) {
            if (roots.any { it in released }) fail("use after explicit release of self-hosted memory", at, roots)
            if (strict && closure(roots).any { it.depth < depth && !it.manual }) {
                fail("strict arena cannot access external managed or unknown storage, copy the input first", at, roots)
            }
        }

        private fun store(owners: Roots, values: Roots, at: SourceSpan, initialize: Boolean = false) {
            val reachable = closure(values)
            for (owner in owners) {
                if (!initialize && owner.depth < depth && !(strict && owner.manual)) {
                    fail("arena cannot write external storage, allocate the destination inside the arena", at, owners + values)
                }
                if (reachable.any { it.depth > owner.depth }) {
                    fail("arena reference escapes through a store, copy into the destination scope", at, owners + values)
                }
                if (owner.space == Space.GLOBAL && reachable.any { it.space !in setOf(Space.GLOBAL) }) {
                    fail("shared object cannot retain private storage", at, owners + values)
                }
                if (owner.manual && reachable.any { !it.manual }) {
                    fail("self-hosted memory cannot retain a managed reference", at, owners + values)
                }
                if (values.isNotEmpty()) edges.getOrPut(owner) { mutableSetOf() }.addAll(values)
            }
        }

        private fun allocated(at: SourceSpan, values: Roots = emptySet()): Roots {
            val owner = Owner(if (allocation == Space.REGION) depth else 0, allocation, at)
            return setOf(owner).also { store(it, values, at, initialize = true) }
        }

        private fun storage(value: Expression): Roots = when (value) {
            is Read -> value.slot.alias?.let(::storage) ?: setOfNotNull(locations[value.slot])
            is GetField -> if (value.receiver.type.byReference) expression(value.receiver) else storage(value.receiver)
            is Deref -> expression(value.reference)
            is SequenceCall -> {
                val roots = expression(value.args.first())
                value.args.drop(1).forEach { expression(it) }
                roots
            }
            else -> expression(value)
        }

        /** Each arm starts after evaluating its guard, without inheriting the
         * effects of the previously visited alternative. Keep the union of
         * possible releases at the join. A plain function exit cannot reach
         * that join, but a surrounding finally must still see it. */
        private fun <T> alternatives(
            arms: List<Pair<Expression, T>>,
            terminates: (T) -> Boolean,
            visitArm: (T) -> Roots,
        ): Roots {
            val slots = contents.keys.filter { it.mutable && it.type.tracked() }
            val joined = slots.associateWith { mutableSetOf<Owner>() }
            val freed = mutableSetOf<Owner>()
            val results = mutableSetOf<Owner>()
            fun merge() {
                freed.addAll(released)
                for (slot in slots) joined.getValue(slot).addAll(contents[slot].orEmpty())
            }
            for ((test, body) in arms) {
                expression(test)
                val before = released.toSet()
                val prior = slots.associateWith { contents[it].orEmpty() }
                results += visitArm(body)
                if (cleanupDepth > 0 || !terminates(body)) merge()
                released.clear()
                released.addAll(before)
                contents.putAll(prior)
            }
            if (arms.lastOrNull()?.first != BooleanLiteral(true)) merge()
            released.clear()
            released.addAll(freed)
            contents.putAll(joined)
            return results
        }

        private fun leaves(body: List<Statement>): Boolean = when (val last = body.lastOrNull()) {
            is Return -> true
            is Evaluate -> last.value is Raise
            is Branch -> last.arms.lastOrNull()?.first == BooleanLiteral(true) && last.arms.all { leaves(it.second) }
            else -> false
        }

        private fun loop(body: List<Statement>, repeating: Boolean, condition: Expression? = null) {
            val previous = released.toSet()
            val visible = closure(contents.values.flatten().toSet())
            loopDepth++
            try {
                condition?.let(::expression)
                visit(body)
            } finally {
                loopDepth--
            }
            val hazard = (released - previous).intersect(visible)
            if (repeating && hazard.isNotEmpty() && body.lastOrNull() != Jump.BREAK && !leaves(body)) {
                fail("loop may release the same self-hosted allocation more than once", site, hazard)
            }
        }

        private fun visit(body: List<Statement>) {
            for (statement in body) when (statement) {
                is StartTask -> {
                    val plan = statement.plan
                    if (depth != 0 || allocation != Space.CALLER) {
                        fail("tasks cannot be created inside a region or an explicit memory scope", plan.location)
                    }
                    for (slot in plan.captures) {
                        val roots = closure(contents[slot].orEmpty())
                        if (roots.any { it.manual || it.depth != 0 || it.space == Space.GLOBAL }) {
                            fail("cannot suspend with a borrowed region or foreign handle", plan.location, roots)
                        }
                    }
                    plan.phases.forEach(::visit)
                    expression(plan.result)
                    visit(plan.cleanup)
                }
                is Let -> {
                    val slot = statement.slot
                    site = slot.source ?: site
                    locations[slot] = Owner(depth, if (depth > 0) Space.REGION else Space.CALLER, site)
                    contents[slot] = statement.initializer?.let(::expression).orEmpty()
                }
                is Assign -> {
                    site = statement.location
                    val roots = expression(statement.value)
                    store(setOfNotNull(locations[statement.slot]), roots, site)
                    val slot = statement.slot
                    val replace = (slot.type as? RefType)?.kind == RefKind.SELF_HOST &&
                        !slot.addressTaken && cleanupDepth == 0 && loopDepth == 0
                    contents[slot] = if (replace) roots else contents[slot].orEmpty() + roots
                }
                is SetRef -> {
                    site = statement.location
                    val target = expression(statement.reference)
                    if (((statement.reference.type as RefType).value as? RecordType)?.identity == true &&
                        target.any { it.manual }) {
                        fail("cannot replace the identity of a manually owned object", statement.location, target)
                    }
                    read(target, statement.location)
                    store(target, expression(statement.value), statement.location)
                }
                is SetField -> {
                    site = statement.location
                    val target = if (statement.receiver.type.byReference) expression(statement.receiver)
                        else storage(statement.receiver)
                    read(target, statement.location)
                    store(target, expression(statement.value), statement.location)
                    if (!statement.receiver.type.byReference) statement.receiver.rootSlot()?.let {
                        contents[it] = contents[it].orEmpty() + closure(target)
                    }
                }
                is Return -> {
                    site = statement.location
                    val roots = closure(expression(statement.value))
                    if (roots.any { it in released }) fail("return contains explicitly released storage", site, roots)
                    if (sharedEntry && fn.result.zigHandle() && roots.any { it.space != Space.GLOBAL })
                        fail("a Zig handle cannot publish private storage", site, roots)
                    returning?.addAll(roots)
                    if (roots.any { it.depth > 0 }) {
                        fail("arena reference escapes through return, use complete and copy the result", site, roots)
                    }
                }
                is Evaluate -> expression(statement.value)
                is Branch -> alternatives(statement.arms, ::leaves) { visit(it); emptySet() }
                is Loop -> loop(statement.body, statement.condition != BooleanLiteral(false), statement.condition)
                is IntRangeLoop -> {
                    expression(statement.first)
                    expression(statement.last)
                    val first = (statement.first as? IntegerLiteral)?.value?.toLong()
                    val last = (statement.last as? IntegerLiteral)?.value?.toLong()
                    val distance = if (first == null || last == null) null
                        else if (statement.down) first - last else last - first
                    loop(statement.body, distance == null || distance + (if (statement.inclusive) 1 else 0) > 1)
                }
                is Jump -> Unit
            }
        }

        private fun region(value: Region): Roots {
            value.buffer?.let { input ->
                val roots = expression(input)
                if (roots.any { !it.manual }) fail("strict buffer must be caller-owned", value.location, roots)
            }
            value.snapshot?.let {
                if (strict && it.binding.type.tracked()) {
                    fail("prepare an object snapshot before entering a strict arena", value.location)
                }
                read(expression(it.source), value.location)
            }
            val saved = allocation
            val previous = region
            val isolated = strict
            val boundary = value.kind == RegionKind.ARENA || value.kind == RegionKind.STRICT
            if (strict && value.kind != RegionKind.STRICT) {
                fail("strict arena cannot enter a non-isolated allocation scope", value.location)
            }
            if (boundary) {
                depth++
                region = value.location
                strict = value.kind == RegionKind.STRICT
            }
            allocation = when (value.kind) {
                RegionKind.ARENA, RegionKind.STRICT -> Space.REGION
                RegionKind.LOCAL -> Space.LOCAL
                RegionKind.GLOBAL -> Space.GLOBAL
                RegionKind.MANUAL -> Space.SELF
            }
            value.snapshot?.let {
                val owner = Owner(depth, Space.REGION, value.location)
                locations[it.binding] = owner
                contents[it.binding] = if (it.binding.type.tracked()) setOf(owner) else emptySet()
            }
            site = value.location
            val result = expression(value.body)
            allocation = saved
            if (!boundary) return result
            strict = isolated
            depth--
            val callback = value.complete
            val slot = value.result
            val exported = if (callback != null && slot != null) {
                locations[slot] = Owner(depth + 1, Space.REGION, value.location)
                contents[slot] = result
                expression(callback)
            } else result
            if (closure(exported).any { it.depth > depth }) {
                val edge = if (value.complete == null) "result" else "complete callback"
                fail("arena reference escapes through $edge, copy the referenced data into the outer scope", value.location,
                    closure(exported))
            }
            region = previous
            return exported
        }

        private fun manual(value: Manual): Roots {
            if (strict) fail("strict arena accepts prepared self-hosted memory only", value.location)
            val argument = expression(value.argument)
            if (value.op == ManualOp.FREE) {
                if (closure(argument).any { it.space == Space.ATTACHED }) fail("cannot free an attached address", value.location, argument)
                if (monitors.any { monitor -> argument.any { it in monitor } }) fail("cannot release a locked object", value.location, argument)
                if (argument.any { it in released }) fail("duplicate explicit release", value.location, argument)
                if (depth > 0) fail("cannot release external memory inside an arena", value.location, argument)
                released.addAll(argument)
                return emptySet()
            }
            val type = (value.type as RefType).value
            val payload = type is RecordType && type.identity && type.layout.scan.isEmpty() && value.op == ManualOp.ALLOC
            if (!payload && type.tracked()) fail("manual memory requires a value without managed references", value.location)
            val space = if (value.op == ManualOp.ATTACH) Space.ATTACHED else Space.SELF
            return setOf(Owner(if (space == Space.ATTACHED && allocation == Space.REGION) depth else 0, space, value.location))
        }

        private fun call(symbol: String, args: List<Roots>, at: SourceSpan): Roots {
            val effects = program.effects.getValue(symbol)
            val target = targets.getValue(symbol)
            if (monitors.isNotEmpty() && symbol in startsWorkers) fail("cannot join workers while holding a monitor", at)
            if (depth > 0 && (effects.escape == Escape.READ_WRITE ||
                    strict && (effects.escape != Escape.NONE || effects.mayShare || effects.maySuspend || effects.unknown))) {
                val path = unsafePath(symbol, emptySet())
                fail("unsafe arena call ${path.joinToString(" -> ")}, move it outside the region", at,
                    path = path.map { targets.getValue(it).location })
            }
            for (index in effects.reads) {
                val borrowed = if (target.zigImport?.transfers != null) closure(args[index]) else args[index]
                read(borrowed, at)
            }
            for (index in effects.replaces) if (args[index].any { it.manual }) {
                fail("cannot replace a manually owned identity via $symbol", at, args[index])
            }
            for (index in effects.releases) {
                val owners = args[index]
                if (closure(owners).any { it.space == Space.ATTACHED }) fail("cannot free an attached address via $symbol", at, owners)
                if (depth > 0) fail("cannot release external memory inside an arena", at, owners)
                if (monitors.any { monitor -> owners.any { it in monitor } }) fail("cannot release a locked object via $symbol", at, owners)
                val aliased = (effects.reads + effects.writes + effects.releases - index).any { other ->
                    args[other].any { it in owners }
                }
                if (aliased || owners.any { it in released }) {
                    fail("release and another access may alias via $symbol", at, owners)
                }
                released += owners
            }
            for (index in effects.writes) store(args[index], emptySet(), at)
            for (edge in effects.stores) store(args[edge.destination], args[edge.source], at)
            fun origin(scope: AllocationOrigin): Owner = when (scope) {
                AllocationOrigin.GLOBAL -> Owner(0, Space.GLOBAL, at)
                AllocationOrigin.LOCAL -> Owner(0, Space.LOCAL, at)
                AllocationOrigin.MANUAL -> Owner(0, Space.SELF, at)
                AllocationOrigin.ATTACHED -> Owner(if (allocation == Space.REGION) depth else 0, Space.ATTACHED, at)
                else -> Owner(if (allocation == Space.REGION) depth else 0, allocation, at)
            }
            val thrown = effects.failureParameters.flatMapTo(mutableSetOf()) { args[it] }
            effects.failureScopes.mapTo(thrown, ::origin)
            raised(thrown, at)
            for (edge in effects.allocationStores) {
                store(args[edge.destination], setOf(origin(edge.scope)), at)
            }
            fun returned(index: Int) = if (target.zigImport?.transfers != null) closure(args[index]) else args[index]
            val result = effects.returns.flatMapTo(mutableSetOf(), ::returned)
            val children = effects.retainedByResult.flatMapTo(mutableSetOf(), ::returned)
            if (effects.resultScopes.isEmpty()) result.addAll(children)
            if (target.result.tracked()) for (scope in effects.resultScopes) {
                val owner = origin(scope)
                store(setOf(owner), children, at, initialize = true)
                result.add(owner)
            }
            return result
        }

        private fun raised(roots: Roots, at: SourceSpan) {
            if (closure(roots).any { it.depth > 0 }) fail("exception contains arena storage", at, roots)
            failures.addAll(roots)
        }

        private fun unsafePath(symbol: String, seen: Set<String>): List<String> {
            if (symbol in seen) return emptyList()
            for (next in targets.getValue(symbol).calls) {
                val effect = program.effects.getValue(next)
                if (effect.unknown || effect.escape == Escape.READ_WRITE || strict && (effect.maySuspend || effect.mayShare)) {
                    val suffix = unsafePath(next, seen + symbol)
                    if (suffix.isNotEmpty()) return listOf(symbol) + suffix
                }
            }
            return listOf(symbol)
        }

        private fun expression(value: Expression): Roots {
            val roots: Roots = when (value) {
                is ReadLine -> {
                    if (depth > 0) fail("move process input outside the arena", value.location)
                    allocated(value.location)
                }
                is Print -> {
                    if (depth > 0) fail("move process output outside the arena", value.location)
                    expression(value.text)
                    emptySet()
                }
                is MonotonicNanos -> {
                    if (strict) fail("host clock is unavailable inside a strict arena", value.location)
                    emptySet()
                }
                is TextCall -> {
                    value.args.forEach { read(expression(it), value.location) }
                    if ((strict && value.op == TextOp.READ_UTF8) || (depth > 0 && value.op == TextOp.WRITE_UTF8)) {
                        fail("use a prepared self-hosted channel inside an arena", value.location)
                    }
                    if (value.type.tracked()) allocated(value.location) else emptySet()
                }
                is Try -> {
                    cleanupDepth++
                    val enclosingReturn = returning
                    val exits = mutableSetOf<Owner>()
                    returning = exits
                    val outer = failures
                    failures = mutableSetOf()
                    val body = expression(value.body)
                    val pending = failures
                    failures = outer
                    if (value.handlers.none { it.type == ThrowableTypes.throwable }) failures += pending
                    val results = body + value.handlers.flatMap {
                        contents[it.slot] = pending
                        expression(it.body)
                    }
                    returning = enclosingReturn
                    val before = released.toSet()
                    visit(value.cleanup)
                    cleanupDepth--
                    if (leaves(value.cleanup)) emptySet() else {
                        // The expression result or a pending return can cross
                        // finally through a field, a value copy or an alias.
                        val invalid = closure(results + exits).intersect(released - before)
                        if (invalid.isNotEmpty()) {
                            fail("finally releases storage retained by the result, return a copy", site, invalid)
                        }
                        enclosingReturn?.addAll(exits)
                        results
                    }
                }
                is Raise -> {
                    val roots = expression(value.throwable)
                    raised(roots, site)
                    emptySet()
                }
                is NewException -> {
                    val message = value.message?.let(::expression).orEmpty()
                    value.format?.values?.forEach { expression(it) }
                    value.cause?.let { message + allocated(it.location, expression(it.value)) } ?: message
                }
                is ExceptionCause -> expression(value.throwable).also { read(it, site) }
                is ExceptionView -> expression(value.throwable)
                is ExceptionName -> { expression(value.throwable); emptySet() }
                is ExceptionMessage -> expression(value.throwable).let { original ->
                    value.materializeAt?.let { original + allocated(it) } ?: original
                }
                is Region -> region(value)
                is Manual -> manual(value)
                is ParallelInt -> {
                    if (monitors.isNotEmpty()) fail("cannot join workers while holding a monitor", value.location)
                    if (depth > 0 || allocation != Space.CALLER && allocation != Space.LOCAL) {
                        fail("workers require an ordinary local context", value.location)
                    }
                    expression(value.count)
                    for (arg in value.captures) {
                        if (arg.type.tracked() || arg.slot.mutable || arg.slot.receiver || arg.slot.alias != null) {
                            fail("worker capture '${arg.slot.name}' needs an independent value or a shared token",
                                value.location, path = listOfNotNull(arg.slot.source))
                        }
                    }
                    allocated(value.location)
                }
                is Synchronized -> {
                    if (strict) fail("strict arena cannot wait for a monitor", value.location)
                    val lock = expression(value.lock)
                    store(lock, emptySet(), value.location)
                    monitors.addLast(lock)
                    try { expression(value.body) } finally { monitors.removeLast() }
                }
                is AtomicAccess -> {
                    val target = expression(value.receiver)
                    value.operands.forEach { expression(it) }
                    read(target, value.location)
                    if (value.op != AtomicOp.LOAD) store(target, emptySet(), value.location)
                    emptySet()
                }
                is StepTask -> {
                    if (depth > 0) fail("cannot resume a task inside an arena", value.location)
                    emptySet()
                }
                NullRef, is EmptyBox -> emptySet()
                is MakeOptional -> value.value?.let(::expression).orEmpty()
                is RequirePresent -> expression(value.value)
                is Shared -> {
                    if (strict || depth > 0 && value.op.changesRoots) {
                        fail("arena cannot publish, revoke or access shared state here", value.location)
                    }
                    val input = value.argument?.let(::expression).orEmpty()
                    if (value.op in setOf(SharedOp.ROOT, SharedOp.WEAK) && closure(input).any { it.space != Space.GLOBAL }) {
                        fail("shared root requires GlobalMemory allocation", value.location, input)
                    }
                    setOf(Owner(0, Space.GLOBAL, value.location))
                }
                is LocalGc -> {
                    if (strict) fail("strict arena cannot request GC", value.location)
                    emptySet()
                }
                is Read -> contents[value.slot].orEmpty().also { read(it, site) }
                is ReadOnly -> expression(value.reference)
                is Deref -> expression(value.reference).also { read(it, site) }
                is Address -> {
                    val target = storage(value.storage).also { read(it, value.location) }
                    if (value.direct || value.storage is Deref || allocation != Space.REGION) target
                    else target + Owner(depth, Space.REGION, value.location)
                }
                is GetField -> closure(expression(value.receiver)).also { read(it, site) }
                is Construct -> {
                    val args = value.values.flatMapTo(mutableSetOf(), ::expression)
                    if (value.type.identity) allocated(value.location, args) else args
                }
                is Copy -> {
                    val input = expression(value.receiver)
                    val args = value.values.filterNotNull().flatMapTo(mutableSetOf(), ::expression)
                    if (value.values.any { it == null } && value.type.layout.scan.isNotEmpty()) args.addAll(closure(input))
                    if (value.type.identity) allocated(site, args) else args
                }
                is ListView -> allocated(value.location, expression(value.original))
                is NewSequence -> {
                    expression(value.size)
                    val args = value.elements.orEmpty().flatMapTo(mutableSetOf(), ::expression)
                    value.initializer?.let { args.addAll(expression(it)) }
                    allocated(value.location, args)
                }
                is SequenceCall -> {
                    val args = value.args.map(::expression)
                    val receiver = args.first()
                    read(receiver, value.location)
                    when (value.op) {
                        SequenceOp.SET, SequenceOp.REPLACE, SequenceOp.ADD -> {
                            store(receiver, args.last(), value.location)
                            closure(receiver)
                        }
                        SequenceOp.COPY -> {
                            val elements = (value.type as SequenceType).element
                            allocated(value.location, if (elements.tracked()) closure(receiver) else emptySet())
                        }
                        SequenceOp.REVERSE -> allocated(value.location, receiver)
                        else -> closure(receiver)
                    }
                }
                is Pack -> expression(value.value).let { if (value.value.type.byReference) it else allocated(site, it) }
                is Unpack -> expression(value.value).also { if (!value.provenReference) read(it, site) }
                is Call -> {
                    val target = targets.getValue(value.symbol)
                    val args = value.arguments.mapIndexed { index, arg ->
                        if (index == 0 && target.member && target.parameters.first().written) storage(arg)
                        else expression(arg)
                    }
                    call(value.symbol, args, value.location)
                }
                is VirtualCall -> {
                    val args = value.args.map(::expression)
                    read(args.first(), value.location)
                    value.targets.values.flatMapTo(mutableSetOf()) { call(it, args, value.location) }
                }
                is TypeTest -> expression(value.value).also { if (value.readsHeader) read(it, site) }
                is Hash -> expression(value.value).also { if (value.value.type is DynamicType) read(it, site) }
                is Convert -> expression(value.value)
                is Unary -> expression(value.value)
                is MachineCall -> { value.args.forEach(::expression); emptySet() }
                is Projected -> { value.args.forEach { read(expression(it), value.location) }; emptySet() }
                is Equal -> (expression(value.left) + expression(value.right)).also {
                    if (value.left.type is DynamicType && value.readsStorage(program)) read(it, site)
                }
                is Binary -> expression(value.left) + expression(value.right)
                is Choice -> alternatives(value.arms, { it is Raise || it is Exit && it.statement is Return }, ::expression)
                is Block -> {
                    val call = value.inlineSite
                    if (call != null) expansion.addLast(call)
                    try {
                        visit(value.statements)
                        expression(value.value)
                    } finally {
                        if (call != null) expansion.removeLast()
                    }
                }
                is Exit -> { visit(listOf(value.statement)); emptySet() }
                is IntTable, is IntegerLiteral, is BooleanLiteral, is Literal, UnitValue -> emptySet()
            }
            return if (value.type.tracked()) roots else emptySet()
        }
    }
}
