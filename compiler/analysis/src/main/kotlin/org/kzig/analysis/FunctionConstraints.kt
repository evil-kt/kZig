package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function
import org.kzig.ir.AllocationKind.*
import org.kzig.ir.EffectConstraint.*
import org.kzig.ir.ThrowableTypes as Errors

/**
 * Infer effects on a closed program *before* consulting the annotations.
 * Facts propagate from callee to caller. A call substitutes storage sources
 * and crosses its own lexical handlers, even if another call already saw
 * exactly the same fact. No annotation changes the generated ABI.
 */
internal class FunctionConstraints(
    private val program: Program,
    private val storage: Map<Expression, BackingStores>,
) {
    private sealed interface Operation
    private data class Allocate(val source: AllocationEffect) : Operation
    private data class Access(val source: AllocationEffect) : Operation
    private data class Failure(val type: ExceptionType, val root: AllocationEffect? = null) : Operation
    private data object Wait : Operation
    private data object Foreign : Operation

    private sealed class Boundary(val outer: Boundary?)
    private class Inline(val limits: List<ConstraintSite>, outer: Boundary?) : Boundary(outer)
    private class DiscardPending(outer: Boundary?) : Boundary(outer)
    private class Handler(
        val arms: List<Catch>, outer: Boundary?, val visit: (Catch, ExceptionType) -> Unit,
    ) : Boundary(outer) {
        val seen = mutableSetOf<ExceptionType>()
    }

    private class Site(val fn: Function, val at: SourceSpan, val boundary: Boundary?, val expansion: SourceSpan?)
    private class Edge(val site: Site, val scope: AllocationKind, val args: List<Expression>)
    private class Path(val site: Site, val reason: String, val next: Path? = null)
    private class Fact(val op: Operation, val path: Path)
    private class Check(val constraint: ConstraintSite, val fact: Fact)
    private data class Requirement(val kind: EffectConstraint, val source: AllocationEffect)

    private val unknown = AllocationEffect(UNKNOWN)
    private val incoming = mutableMapOf<String, MutableList<Edge>>()
    private val summaries = program.functions.associate { it.symbol to linkedMapOf<Operation, Path>() }
    private val work = ArrayDeque<Fact>()
    private val checks = ArrayDeque<Check>()
    private val pending = mutableMapOf<String, MutableMap<Requirement, Check>>()

    fun run(): Program {
        program.functions.forEach { Collect(it).run() }
        while (work.isNotEmpty()) {
            val fact = work.removeFirst()
            if (!escapes(fact)) continue
            val symbol = fact.path.site.fn.symbol
            if (summaries.getValue(symbol).putIfAbsent(fact.op, fact.path) != null) continue
            for (edge in incoming[symbol].orEmpty()) forward(fact, edge, work::addLast)
        }
        for (fn in program.functions) for (limit in fn.constraints) {
            for ((op, path) in summaries.getValue(fn.symbol)) check(limit, Fact(op, path))
        }
        validate()
        return program.copy(
            effects = program.effects.mapValues { (symbol, effect) ->
                val ops = summaries.getValue(symbol).keys
                val allocations = linkedSetOf<AllocationEffect>()
                val accesses = linkedSetOf<AllocationEffect>()
                val failures = linkedSetOf<String>()
                for (op in ops) when (op) {
                    is Allocate -> {
                        allocations += op.source
                        if (NO_SHARED.checkStorage(op.source.kind) != ConstraintResult.SATISFIED) accesses += op.source
                    }
                    is Access -> accesses += op.source
                    is Failure -> failures += op.type.name
                    Wait -> Unit
                    Foreign -> { allocations += unknown; accesses += unknown }
                }
                effect.copy(allocations = allocations, sharedAccesses = accesses, escapingExceptions = failures,
                    mayBlock = Wait in ops || Foreign in ops, unverifiedEffects = Foreign in ops)
            },
            functions = program.functions.map { fn ->
                val requirements = pending[fn.symbol]?.keys ?: return@map fn
                fun sources(kind: EffectConstraint) = requirements.filter { it.kind == kind }
                    .mapTo(linkedSetOf()) { it.source }
                fn.copy(requiresNonGc = sources(NO_GC_ALLOC), requiresNonShared = sources(NO_SHARED),
                    requiresNonRoot = sources(NO_THROW))
            },
        )
    }

    /** Interleave catch and inline boundaries. An outer caller's catch cannot
     * discharge @NoThrow on an expanded callee. A catch inside it can. */
    private fun escapes(fact: Fact): Boolean {
        val op = fact.op
        if (op is Access && NO_SHARED.checkStorage(op.source.kind) == ConstraintResult.SATISFIED) return false
        var boundary = fact.path.site.boundary
        while (boundary != null) {
            when (boundary) {
                is Inline -> for (limit in boundary.limits) check(limit, fact)
                is DiscardPending -> if (op is Failure) return false
                is Handler -> if (op is Failure) {
                    val arm = boundary.arms.firstOrNull { op.type.extends(it.type) }
                    if (arm != null) {
                        if (boundary.seen.add(op.type)) boundary.visit(arm, op.type)
                        return false
                    }
                }
            }
            boundary = boundary.outer
        }
        return true
    }

    private fun check(limit: ConstraintSite, fact: Fact) {
        val applies = when (fact.op) {
            is Allocate -> limit.kind == NO_ALLOC || limit.kind == NO_GC_ALLOC || limit.kind == NO_SHARED
            is Access -> limit.kind == NO_SHARED
            is Failure -> limit.kind == NO_THROW
            Wait -> limit.kind == NO_BLOCK
            Foreign -> true
        }
        if (applies) checks += Check(limit, fact)
    }

    private fun owners(value: Expression, nested: Boolean, allocation: Boolean): Set<AllocationEffect> {
        val stores = storage[value] ?: return setOf(unknown)
        val sources = if (nested) stores.contents else stores.direct
        // A literal or null has no backing heap. A list growth still needs
        // positive evidence of the allocator used by its existing buffer.
        return if (allocation && sources.isEmpty()) setOf(unknown) else sources
    }

    private fun forward(fact: Fact, edge: Edge, consume: (Fact) -> Unit) {
        val path = Path(edge.site, "call", fact.path)
        val origin = when (val op = fact.op) {
            is Allocate -> op.source
            is Access -> op.source
            is Failure -> op.root ?: run { consume(Fact(op, path)); return }
            else -> { consume(Fact(op, path)); return }
        }
        fun send(source: AllocationEffect) {
            val op = when (fact.op) {
                is Allocate -> Allocate(source)
                is Failure -> rootFailure(source) ?: return
                else -> Access(source)
            }
            consume(Fact(op, path))
        }
        when (origin.kind) {
            CURRENT -> send(AllocationEffect(edge.scope))
            PARAMETER, CONTENTS -> {
                val value = edge.args.getOrNull(requireNotNull(origin.parameter))
                // A direct outer borrow says nothing about descriptors in
                // its payload. Only the parameter itself can use this proof.
                if (fact.op is Failure && origin.kind == PARAMETER &&
                    value?.type is RefType && !value.requiresRootCheck()) return
                if (value == null) send(unknown)
                else owners(value, origin.kind == CONTENTS, fact.op is Allocate).forEach(::send)
            }
            else -> send(origin)
        }
    }

    /** Only a versioned shared root can fail the handle validity check.
     * Keep a generic Ref conditional until its actual origin is known. */
    private fun rootFailure(source: AllocationEffect): Failure? = when (source.kind) {
        GLOBAL -> Failure(Errors.state)
        CURRENT, PARAMETER, CONTENTS, UNKNOWN -> Failure(Errors.state, source)
        LOCAL, HOST, MANUAL, REGION -> null
    }

    private fun validate() {
        if (checks.isEmpty()) return
        val implicitEntries = program.functions.none { it.linkage == Linkage.EXPORT }
        var unresolved: Check? = null
        while (checks.isNotEmpty()) {
            val check = checks.removeFirst()
            val fact = check.fact
            val fn = fact.path.site.fn
            val kind = check.constraint.kind
            val target = when (val op = fact.op) {
                is Allocate -> op.source
                is Access -> op.source
                is Failure -> op.root ?: fail(check, "uncaught ${op.type.name}")
                Wait -> fail(check, "potentially blocking operation")
                Foreign -> unknown
            }
            if (target.kind == UNKNOWN) {
                if (unresolved == null) unresolved = check
                continue
            }
            val verdict = if (fact.op is Failure) ConstraintResult.UNRESOLVED else kind.checkStorage(target.kind)
            when (verdict) {
                ConstraintResult.SATISFIED -> continue
                ConstraintResult.VIOLATED -> failStorage(check, target.kind)
                ConstraintResult.UNRESOLVED -> Unit
            }
            // Different restrictions on the same symbolic source must each
            // cross every edge, including in a recursive component.
            val bySource = pending.getOrPut(fn.symbol) { linkedMapOf() }
            if (bySource.putIfAbsent(Requirement(kind, target), check) != null) continue
            if (fn.linkage == Linkage.EXPORT || implicitEntries && fn.symbol !in incoming) {
                if (target.kind == CURRENT) {
                    if (kind.checkStorage(LOCAL) == ConstraintResult.VIOLATED) failStorage(check, LOCAL)
                } else if (unresolved == null) unresolved = check
            }
            for (edge in incoming[fn.symbol].orEmpty()) {
                forward(fact, edge) { checks += Check(check.constraint, it) }
            }
        }
        if (implicitEntries && pending.isNotEmpty()) {
            // A dead call cannot establish a context for a recursive component.
            val outgoing = mutableMapOf<String, MutableSet<String>>()
            for ((callee, edges) in incoming) for (edge in edges) {
                outgoing.getOrPut(edge.site.fn.symbol) { mutableSetOf() }.add(callee)
            }
            val reachable = mutableSetOf<String>()
            val queue = ArrayDeque(program.functions.map { it.symbol } - incoming.keys)
            while (queue.isNotEmpty()) {
                val symbol = queue.removeFirst()
                if (reachable.add(symbol)) queue.addAll(outgoing[symbol].orEmpty())
            }
            for (symbol in pending.keys - reachable) {
                fail(pending.getValue(symbol).values.first(), "recursive context has no entry", unverified = true)
            }
        }
        unresolved?.let {
            val reason = if (it.fact.op == Foreign) "external function without a verified body" else "unresolved storage source"
            fail(it, reason, unverified = true)
        }
    }

    private fun failStorage(check: Check, domain: AllocationKind): Nothing {
        val detail = if (check.fact.op is Allocate) "allocation in $domain" else "access to $domain storage"
        fail(check, detail)
    }

    private fun fail(check: Check, detail: String, unverified: Boolean = false): Nothing {
        val constraint = check.constraint
        val path = generateSequence(check.fact.path) { it.next }.toList()
        val trace = path.map { it.site.fn.sourceName.removePrefix("kzig.stdlib.") } + path.last().reason
        val first = path.first().site
        val location = if (first.at.module == STDLIB_MODULE) first.expansion ?: first.at else first.at
        val related = (listOf(constraint.location) + path.flatMap { listOfNotNull(it.site.expansion, it.site.at) })
            .distinct() - location
        val reason = if (unverified) "cannot prove" else "violated"
        throw CompilationError(Diagnostic(
            Stage.IR, "$reason @${constraint.kind.annotation} on ${constraint.name} ($detail): ${trace.joinToString(" -> ")}",
            location, related = related,
        ))
    }

    private inner class Collect(
        val fn: Function,
        private var scope: AllocationKind = CURRENT,
        private var at: SourceSpan = fn.location,
        private var boundary: Boundary? = null,
        private var expansion: SourceSpan? = null,
        private val caught: Map<Slot, ExceptionType> = emptyMap(),
    ) : Walker() {
        private fun site(where: SourceSpan) = Site(fn, where, boundary, expansion)

        fun run() {
            if (fn.linkage.imported) {
                if (fn.zigImport?.bundled != true) emit(Foreign, "unverified external call", fn.location)
                return
            }
            fn.parameters.forEach(::promoted)
            statements(fn.body)
        }

        private fun emit(op: Operation, why: String, where: SourceSpan = at) {
            work += Fact(op, Path(site(where), why))
        }

        private fun fault(type: ExceptionType, why: String, where: SourceSpan = at) =
            emit(Failure(type), why, where)

        private fun allocate(why: String, where: SourceSpan, domain: AllocationKind = scope,
                             failure: ExceptionType = Errors.memory) {
            emit(Allocate(AllocationEffect(domain)), why, where)
            fault(failure, why, where)
        }

        private fun access(value: Expression, why: String, where: SourceSpan = at, nested: Boolean = false) {
            if (!value.type.tracked()) return
            for (owner in owners(value, nested, allocation = false)) emit(Access(owner), why, where)
        }

        private fun shared(why: String, where: SourceSpan) = emit(Access(AllocationEffect(GLOBAL)), why, where)

        private fun checkRoot(ref: Expression, why: String) {
            if (ref.requiresRootCheck()) for (owner in owners(ref, nested = false, allocation = false)) {
                rootFailure(owner)?.let { emit(it, why) }
            }
        }

        private fun promoted(slot: Slot) {
            if (slot.promoted) allocate("escaped borrow of ${slot.name}", slot.source ?: at)
        }

        private fun edge(symbol: String, args: List<Expression>, where: SourceSpan, domain: AllocationKind = scope) {
            val edge = Edge(site(where), domain, args)
            incoming.getOrPut(symbol) { mutableListOf() } += edge
            // A newly reached handler may call a function whose facts were
            // already propagated. Replay them for this edge only.
            for ((op, path) in summaries.getValue(symbol)) forward(Fact(op, path), edge, work::addLast)
        }

        private fun handle(e: Try) {
            val outer = boundary
            val after = if (e.cleanup.terminates()) DiscardPending(outer) else outer
            val domain = scope
            val start = at
            val caller = expansion
            boundary = if (e.handlers.isEmpty()) after else Handler(e.handlers, after) { arm, type ->
                // Only a matching failure makes a catch reachable. A rethrow
                // of its binding has the incoming dynamic type.
                Collect(fn, domain, arm.slot.source ?: start, after, caller, caught + (arm.slot to type))
                    .expression(arm.body)
            }
            expression(e.body)
            boundary = outer
            statements(e.cleanup)
        }

        private fun region(e: Region) {
            e.buffer?.let {
                expression(it)
                fault(Errors.argument, "invalid arena buffer", e.location)
            }
            e.snapshot?.let {
                expression(it.source)
                if (it.binding.type.tracked()) {
                    access(it.source, "arena snapshot", e.location, nested = true)
                    allocate("arena input snapshot", e.location, REGION)
                }
            }
            val outer = scope
            scope = when (e.kind) {
                RegionKind.LOCAL -> LOCAL
                RegionKind.GLOBAL -> { shared("GlobalMemory", e.location); GLOBAL }
                RegionKind.MANUAL -> MANUAL
                RegionKind.STRICT, RegionKind.ARENA -> REGION
            }
            expression(e.body)
            scope = outer
            e.complete?.let(::expression)
        }

        private fun block(e: Block) {
            if (!fallThrough(e.statements)) return
            val outer = boundary
            val caller = expansion
            if (e.inlineConstraints.isNotEmpty()) boundary = Inline(e.inlineConstraints, outer)
            e.inlineSite?.let { if (it.module != STDLIB_MODULE) expansion = it }
            expression(e.value)
            expansion = caller
            boundary = outer
        }

        override fun statements(body: List<Statement>) { fallThrough(body) }

        private fun fallThrough(body: List<Statement>): Boolean {
            for (step in body) {
                statement(step)
                if (step.stops()) return false
            }
            return true
        }

        private fun Statement.stops(): Boolean = when (this) {
            is Return, is Jump -> true
            is Evaluate -> value.type == Scalar.NEVER
            is Branch -> {
                val possible = arms.takeWhile { it.first != BooleanLiteral(true) }
                val last = arms.getOrNull(possible.size)
                last != null && last.second.any { it.stops() } &&
                    possible.all { (test, arm) -> test == BooleanLiteral(false) || arm.any { it.stops() } }
            }
            else -> false
        }

        private fun <T> alternatives(arms: List<Pair<Expression, T>>, visit: (T) -> Unit) {
            for ((condition, arm) in arms) {
                expression(condition)
                if (condition != BooleanLiteral(false)) visit(arm)
                if (condition == BooleanLiteral(true)) break
            }
        }

        override fun statement(s: Statement) {
            val previous = at
            when (s) {
                is Branch -> return alternatives(s.arms, ::statements)
                is Loop -> if (!s.testAfter && s.condition == BooleanLiteral(false)) return
                is Let -> { at = s.slot.source ?: at; promoted(s.slot) }
                is IntRangeLoop -> promoted(s.slot)
                is Return -> at = s.location
                is Assign -> at = s.location
                is SetField -> {
                    at = s.location
                    if (s.receiver.type.byReference) access(s.receiver, "field write ${s.field.name}")
                }
                is SetRef -> {
                    at = s.location
                    access(s.reference, "Ref write")
                    checkRoot(s.reference, "invalid root write")
                }
                is StartTask -> {
                    allocate("task frame", s.plan.location, LOCAL, Errors.state)
                    return // An experimental task runs synchronously at resume, not creation.
                }
                else -> Unit
            }
            super.statement(s)
            at = previous
        }

        override fun expression(e: Expression) {
            when (e) {
                is Choice -> return alternatives(e.arms, ::expression)
                is Try -> return handle(e)
                is Region -> return region(e)
                is Block -> return block(e)
                else -> Unit
            }
            super.expression(e)
            e.currentAllocation(at) { reason, where -> allocate(reason, where) }
            e.implicitFailures(at, ::fault)
            when (e) {
                is Projected -> if (e.op == ZigOp.INVOKE) emit(Foreign, "native callback", e.location)
                is Call -> {
                    if (e.zig?.transfers != null) allocate("Zig conversion scratch", e.location, HOST)
                    if (e.zig != null) e.arguments.forEach { access(it, "Zig borrow", e.location, nested = e.zig?.transfers != null) }
                    edge(e.symbol, e.arguments, e.location)
                }
                is VirtualCall -> {
                    access(e.args.first(), "virtual dispatch", e.location)
                    e.targets.values.forEach { edge(it, e.args, e.location) }
                }
                is Raise -> {
                    val value = e.throwable
                    val exact = when (value) {
                        is NewException -> value.type
                        is Read -> caught[value.slot]
                        else -> null
                    }
                    val declared = value.type as? ExceptionType ?: Errors.throwable
                    val types = if (exact != null) listOf(exact)
                        else program.exceptions.filter { it.extends(declared) }.ifEmpty { listOf(declared) }
                    for (type in types) fault(type, "throw ${type.name}", e.location ?: at)
                }
                is GetField -> {
                    if (e.receiver.type.byReference) access(e.receiver, "field read ${e.field.name}")
                    if (e.type.tracked()) access(e, "field transfer ${e.field.name}")
                }
                is Copy -> if (e.receiver.type.byReference) access(e.receiver, "copy ${e.type}")
                is Deref -> {
                    access(e.reference, "Ref read")
                    checkRoot(e.reference, "invalid root access")
                    if (e.type.tracked()) access(e, "Ref transfer")
                }
                is Unpack -> if (!e.provenReference) access(e.value, "unbox")
                is TypeTest -> if (e.readsHeader) access(e.value, "read object type")
                is Hash -> access(e.value, "hashCode", nested = true)
                is Equal -> if (e.readsStorage(program)) {
                    access(e.left, "equals", nested = true)
                    access(e.right, "equals", nested = true)
                }
                is ExceptionMessage -> access(e.throwable, "exception message")
                is ExceptionCause -> access(e.throwable, "exception cause")
                is ListView -> access(e.original, "list view", e.location)
                is SequenceCall -> {
                    val receiver = e.args.first()
                    access(receiver, "collection ${e.op}", e.location)
                    if (e.op == SequenceOp.GET && e.type.tracked()) access(e, "element transfer", e.location)
                    if (e.op == SequenceOp.ADD) {
                        for (owner in owners(receiver, nested = false, allocation = true)) {
                            emit(Allocate(owner), "possible list growth", e.location)
                        }
                    }
                }
                is TextCall -> e.args.forEach { access(it, "text ${e.op}", e.location, e.op == TextOp.DYNAMIC) }
                is Address -> if (!e.direct && e.storage !is Deref) allocate("borrow descriptor", e.location)
                is Manual -> when (e.op) {
                    ManualOp.ALLOC -> allocate("SelfHostMemory.alloc", e.location, MANUAL)
                    ManualOp.ATTACH -> allocate("attached address descriptor", e.location, failure = Errors.argument)
                    ManualOp.FREE -> Unit
                }
                is Shared -> {
                    shared("global ${e.op}", e.location)
                    when (e.op) {
                        SharedOp.ROOT, SharedOp.OPEN -> allocate("global root descriptor", e.location, LOCAL)
                        SharedOp.WEAK, SharedOp.OPEN_WEAK -> allocate("weak root registration", e.location, HOST)
                        SharedOp.COLLECT -> emit(Wait, "GlobalGC.collect", e.location)
                        else -> Unit
                    }
                }
                is LocalGc -> if (e.op == GcOp.COLLECT) emit(Wait, "LocalGC.collect", e.location)
                is Synchronized -> {
                    access(e.lock, "monitor", e.location)
                    emit(Wait, "synchronized", e.location)
                }
                is AtomicAccess -> access(e.receiver, "atomic ${e.op}", e.location)
                is ParallelInt -> {
                    allocate("parallel result", e.location, LOCAL)
                    emit(Wait, "parallelInt join", e.location)
                    edge(e.symbol, listOf(e.count) + e.captures, e.location, LOCAL)
                }
                is StepTask -> {
                    if (e.op == TaskOp.RESUME) {
                        e.plan.phases.forEach(::statements)
                        expression(e.plan.result)
                    }
                    if (e.op != TaskOp.RESULT) statements(e.plan.cleanup)
                }
                is ReadLine -> {
                    emit(Wait, "standard input", e.location)
                    allocate("UTF-8 decoding", e.location)
                    allocate("input buffer", e.location, HOST)
                }
                is Print -> {
                    emit(Wait, "standard output", e.location)
                    access(e.text, "output text", e.location)
                    allocate("possible output buffer", e.location, HOST)
                }
                else -> Unit
            }
        }
    }
}
