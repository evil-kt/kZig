package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function

/** Follow each function in each allocation context. A method called only inside
 * arena does not force the caller to carry a managed heap. */
internal class Capabilities(private val program: Program, private val profile: Profile) {
    private val reasons = linkedMapOf<String, String>()
    private val visited = mutableSetOf<Pair<String, RegionKind>>()
    private val lookup = program.functions.associateBy { it.symbol }
    private val reached = mutableSetOf<String>()
    private var optional = false
    private val monitors = linkedSetOf<RecordType>()
    private val snapshots = linkedSetOf<KType>()
    private val handleAccesses = mutableSetOf<String>()
    private val sharedShapes = mutableSetOf<KType>()
    private val tags = mutableSetOf<KType>()
    private val sequences = linkedSetOf<SequenceType>()
    private val stackObjects = mutableSetOf<RecordType>()
    private val materializedObjects = mutableSetOf<RecordType>()
    private val direct = mutableSetOf<String>()
    private val forwarding = mutableMapOf<String, MutableSet<String>>()

    /** A strict arena supplies its own allocator. Calls made inside it do
     * not impose that argument on the caller of the enclosing function.
     * Leave GC attachment decisions on the existing conservative graph. */
    private fun allocatorParameters(): Set<String>? {
        if ("isolated" !in reasons || "local-gc" in reasons || "shared" in reasons) return null
        val required = direct.toMutableSet()
        do {
            val upstream = forwarding.filterValues { targets -> targets.any { it in required } }.keys
        } while (required.addAll(upstream))
        return required.intersect(program.allocatorUsers)
    }

    fun select(): Program {
        val public = program.kotlinEntries
        val exports = program.functions.filter { it.linkage == Linkage.EXPORT || it.symbol in public }
        val roots = exports.ifEmpty { program.functions.filter { it.linkage != Linkage.ZIG } }
        for (fn in roots) analyze(fn, RegionKind.LOCAL, emptyList())
        val managed = exports.firstOrNull { it.symbol in public && (it.hasZigHandles() || it.symbol in program.allocatorArguments) }
        val record = program.kotlinClasses.keys.firstOrNull { it.zigHandle() }
        val location = managed?.location ?: record?.source
        if (location != null) {
            val owner = managed?.symbol ?: record?.qualifiedName
            for (key in listOf("local-gc", "managed-exports"))
                requireCapability(key, "$owner -> Zig handle -> $key", location)
        }
        for (recordType in program.records) {
            val field = recordType.fields.firstOrNull { containsClosure(it.type) } ?: continue
            for (key in listOf("local-gc", "zig-closures"))
                requireCapability(key, "${recordType.qualifiedName}.${field.name} -> ZigClosure -> $key", field.source)
        }
        val functions = program.functions.filter { it.symbol in reached }.map {
            if ("shared" in reasons && it.symbol in handleAccesses) it.copy(mayFail = true) else it
        }
        val fields = program.records.flatMap { record -> record.fields.map { it.type } }.flatMap { t ->
            if (t is OptionalType) listOf(t, t.payload) else listOf(t)
        }
        // All Throwable views have the same payload. Their precise class is
        // carried by the failure code, even if widened before boxing.
        val dynamic = program.dynamicTypes.filter { it in tags }.mapTo(linkedSetOf()) {
            if (it is ExceptionType) ThrowableTypes.throwable else it
        }
        // A list may be widened before erasure. Its header describes the
        // original allocation even when the caller sees a supertype.
        if (dynamic.any { it is SequenceType }) dynamic.addAll(sequences)
        return program.copy(
            functions = functions,
            extractedRegions = program.extractedRegions?.filter { it.symbol in reached },
            dynamicTypes = dynamic.toList(),
            sequenceTypes = sequences,
            headerlessTypes = stackObjects.filterTo(linkedSetOf()) {
                it !in materializedObjects && it !in tags && it !in monitors && it !in snapshots
            },
            usesSequences = "sequences" in reasons || fields.any { it is SequenceType },
            usesDynamic = "dynamic" in reasons || fields.any { it is DynamicType },
            usesRefs = snapshots.isNotEmpty() || "references" in reasons || "manual" in reasons || fields.any { it is RefType },
            usesRegions = "arena" in reasons || "shared" in reasons,
            usesManual = "manual" in reasons,
            usesOptional = optional || fields.any { it is OptionalType },
            monitorTypes = monitors.toSet(),
            snapshotTypes = snapshots.toList(),
            usesText = "string" in reasons || fields.any { it == TextType },
            profile = profile,
            capabilities = reasons.toMap(),
            callerAllocators = allocatorParameters(),
        )
    }

    private fun analyze(fn: Function, scope: RegionKind, previous: List<String>) {
        if (!visited.add(fn.symbol to scope)) return
        reached.add(fn.symbol)
        if (fn.temporary || fn.worker || fn.parameters.any { it.promoted }) direct.add(fn.symbol)
        val visitor = Visitor(fn, if (fn.temporary) RegionKind.ARENA else scope, previous + fn.symbol)
        if (fn.entry) {
            visitor.need("process", "main", fn.location)
            if (fn.parameters.isNotEmpty()) {
                visitor.need("process-arguments", "Array<String>", fn.location)
                visitor.need("allocator", "argument decoding", fn.location)
            }
        }
        if (fn.temporary) visitor.need("temporary", "bulk reclaim", fn.location)
        fn.parameters.forEachIndexed { i, slot ->
            if (fn.zigImport?.parameters?.get(i)?.comptime != true) visitor.type(slot.type, fn.location)
        }
        visitor.type(fn.result, fn.location)
        visitor.statements(fn.body)
        if (fn.symbol in program.throwing) {
            visitor.need("exceptions", "failure propagation", fn.location)
            if (profile.stackTraces) visitor.need("stack-traces", "exception sites", fn.location)
        }
    }

    private fun containsClosure(type: KType): Boolean = when (type) {
        is ZigNative -> type.zigClosure() || type.arguments.any(::containsClosure)
        is SequenceType -> containsClosure(type.element)
        is OptionalType -> containsClosure(type.payload)
        else -> false
    }

    private fun requireCapability(key: String, chain: String, where: SourceSpan) {
        reasons.putIfAbsent(key, chain)
        val disabled = when {
            !profile.runtime -> "--no-runtime"
            !profile.experimentalTasks && key == "experimental-tasks" -> "missing --experimental-tasks"
            !profile.threads && key == "experimental-tasks" -> "--single-threaded"
            profile.resolvedTarget.isFreestanding &&
                key in setOf("local-gc", "shared", "manual", "process", "hosted-io", "monitors", "workers") ->
                "target ${profile.resolvedTarget.name}"
            !profile.stdlib && key == "stdlib" -> "--nostd"
            profile.sdk == Sdk.NONE && key == "stdlib" -> "--sdk=none"
            (profile.sdk == Sdk.NONE || profile.sdk == Sdk.CORE) &&
                key in setOf("hosted-io", "process-arguments") -> "--sdk=${profile.sdkName}"
            !profile.gc && (key == "local-gc" || key == "shared") -> "--no-gc"
            !profile.exceptions && key == "exceptions" -> "--no-exceptions"
            !profile.threads && key in setOf("shared", "monitors", "workers") -> "--single-threaded"
            else -> return
        }
        throw CompilationError(Diagnostic(Stage.IR, "$disabled disables a required capability: $chain", where))
    }

    private inner class Visitor(val fn: Function, var scope: RegionKind, val path: List<String>) : Walker() {
        private var at = fn.location
        private var inherited = true

        private fun invoke(target: String) {
            if (inherited) forwarding.getOrPut(fn.symbol) { mutableSetOf() }.add(target)
            analyze(lookup.getValue(target), scope, path)
        }

        fun need(key: String, why: String, where: SourceSpan = at) {
            if (inherited && key == "allocator") direct.add(fn.symbol)
            val chain = (path + why + key).joinToString(" -> ")
            requireCapability(key, chain, where)
        }

        fun type(t: KType, where: SourceSpan) {
            when (t) {
                is ZigNative -> if (containsClosure(t)) {
                    need("local-gc", "ZigClosure", where)
                    need("zig-closures", "ZigClosure", where)
                }
                is SequenceType -> {
                    sequences += t
                    need("sequences", t.kind.name, where)
                    if (t.kind != SequenceKind.ARRAY) need("stdlib", "List", where)
                    type(t.element, where)
                }
                is OptionalType -> { optional = true; type(t.payload, where) }
                is RecordType -> if (t.atomic != null) {
                    need("atomics", t.qualifiedName, where)
                    need("stdlib", t.qualifiedName, where)
                }
                is RefType -> need("references", t.kind.name, where)
                is DynamicType -> need("dynamic", t.name, where)
                TextType -> { need("string", "String", where); need("stdlib", "String", where) }
                is ExceptionType -> need("exceptions", t.name, where)
                else -> Unit
            }
        }

        private fun checkCapture(slot: Slot, where: SourceSpan) {
            val visited = mutableSetOf<KType>()
            fun safe(t: KType): Boolean {
                if (!visited.add(t)) return true
                return when (t) {
                    is RefType, is DynamicType, is ExceptionType -> false
                    is ZigNative -> !t.hasAddress && t.kind !in setOf(NativeKind.TYPE, NativeKind.LENGTH, NativeKind.OPAQUE)
                    is RecordType -> t.fields.all { safe(it.type) }
                    is OptionalType -> safe(t.payload)
                    is SequenceType -> safe(t.element)
                    else -> true
                }
            }
            if (slot.addressTaken || slot.alias != null || !safe(slot.type)) throw CompilationError(
                Diagnostic(Stage.IR, "ZigClosure cannot capture borrowed or native address storage '${slot.name}'", where))
            snapshot(slot.type, "ZigClosure capture ${slot.name}", where)
        }

        /** Only concrete data graphs can be copied completely. Visit each
         * concrete type once, including cycles through identity edges. */
        private fun snapshot(t: KType, path: String, where: SourceSpan) {
            fun reject(): Nothing = throw CompilationError(Diagnostic(
                Stage.IR, "cannot snapshot $path (${t.name}), provide independent data or a prepared manual channel", where,
            ))
            if (t == Scalar.UNIT || t == Scalar.NEVER) reject()
            type(t, where)
            if (!t.tracked() || !snapshots.add(t)) return
            when (t) {
                is RecordType -> {
                    if (t.atomic != null) reject()
                    for (field in t.fields) snapshot(field.type, "$path.${field.name}", where)
                }
                is SequenceType -> {
                    if (t.kind != SequenceKind.ARRAY && t.kind != SequenceKind.ARRAY_LIST) reject()
                    snapshot(t.element, "$path[]", where)
                }
                is OptionalType -> snapshot(t.payload, "$path?", where)
                TextType -> Unit
                else -> reject()
            }
        }

        private fun allocation(why: String, where: SourceSpan = at) {
            need("allocator", why, where)
            when (scope) {
                RegionKind.LOCAL -> need("local-gc", why, where)
                RegionKind.GLOBAL -> need("shared", why, where)
                RegionKind.MANUAL -> throw CompilationError(Diagnostic(
                    Stage.IR, "implicit allocation in SelfHostMemory has no release handle: " +
                        (path + why).joinToString(" -> ") + ". Use SelfHostMemory.alloc(value) or arena", where,
                ))
                RegionKind.STRICT, RegionKind.ARENA -> need("arena", why, where)
            }
        }

        // Explicit handles can point to per-invocation descriptors. Publish
        // their targets as ordinary identity edges or pass a stable token.
        private fun sharedStorage(t: KType, path: String, where: SourceSpan) {
            if (scope != RegionKind.GLOBAL || !sharedShapes.add(t)) return
            when (t) {
                is RefType -> throw CompilationError(Diagnostic(
                    Stage.IR, "shared storage cannot retain a thread-local Ref descriptor at $path, " +
                        "use a shared object or GlobalMemory.token", where,
                ))
                is RecordType -> t.fields.forEach { sharedStorage(it.type, "$path.${it.name}", where) }
                is SequenceType -> sharedStorage(t.element, "$path[]", where)
                is OptionalType -> sharedStorage(t.payload, "$path?", where)
                else -> Unit
            }
        }

        private fun checkHandle(reference: Expression) {
            if ((reference.type as? RefType)?.mayHoldRoot == true) handleAccesses.add(fn.symbol)
        }

        override fun statement(s: Statement) {
            if (s is SetRef) checkHandle(s.reference)
            if (s is StartTask) {
                if (scope != RegionKind.LOCAL) throw CompilationError(Diagnostic(
                    Stage.IR, "task frames cannot be bound to $scope", s.plan.location,
                ))
                need("experimental-tasks", "task frame", s.plan.location)
                need("local-gc", "suspended roots", s.plan.location)
            }
            if (s is Let) {
                at = s.slot.source ?: at
                type(s.slot.type, at)
                if (s.slot.promoted) {
                    sharedStorage(s.slot.type, s.slot.name, at)
                    allocation("escaped borrow")
                }
            }
            if (s is IntRangeLoop && s.slot.promoted && inherited) direct.add(fn.symbol)
            if (s is Return) at = s.location
            super.statement(s)
        }

        override fun expression(e: Expression) {
            type(e.type, at)
            // Dispatch tables refer to layout and equality helpers even when
            // the source only performs a type test. Discard unreachable tags.
            when (e) {
                is Construct -> if (e.type.identity) {
                    if (e.stack) stackObjects += e.type else materializedObjects += e.type
                }
                is Copy -> if (e.type.identity) materializedObjects += e.type
                is Shared -> e.subject?.let { materializedObjects += it }
                is TypeTest -> if (e.value.type is DynamicType) {
                    tags.add(e.target)
                    type(e.target, at)
                }
                is Pack -> tags.add(e.value.type)
                is Unpack -> if (e.value.type is DynamicType) tags.add(e.target)
                is VirtualCall -> tags.addAll(e.targets.keys)
                is ListView -> {
                    val element = (e.original.type as SequenceType).element
                    tags.add((element as? OptionalType)?.payload ?: element)
                }
                else -> Unit
            }
            if (e is Deref) checkHandle(e.reference)
            if (scope == RegionKind.GLOBAL) when (e) {
                is Construct -> if (e.type.identity && !e.manual) sharedStorage(e.type, e.type.qualifiedName, e.location)
                is Copy -> if (e.type.identity) sharedStorage(e.type, e.type.qualifiedName, at)
                is NewSequence -> sharedStorage(e.type, "sequence", e.location)
                is Pack -> sharedStorage(e.value.type, "box", at)
                else -> Unit
            }
            if (e is Region) {
                e.buffer?.let { need("manual", "caller buffer", e.location); expression(it) }
                e.snapshot?.let {
                    expression(it.source)
                    val type = it.binding.type
                    snapshot(type, "input", e.location)
                    if (type.tracked()) need("snapshot", "input graph", e.location)
                }
                val outer = scope
                val caller = inherited
                inherited = e.kind == RegionKind.LOCAL
                scope = e.kind
                when (scope) {
                    RegionKind.ARENA -> need("arena", "region", e.location)
                    RegionKind.STRICT -> {
                        need("arena", "strict region", e.location)
                        need("isolated", "strict region", e.location)
                    }
                    RegionKind.GLOBAL -> need("shared", "GlobalMemory", e.location)
                    RegionKind.MANUAL -> need("manual", "SelfHostMemory", e.location)
                    RegionKind.LOCAL -> Unit
                }
                expression(e.body)
                scope = outer
                inherited = caller
                e.complete?.let(::expression)
                return
            }
            val zig = (e as? Call)?.zig
            // Comptime literals become Zig syntax, not runtime String storage.
            if (e is Call && zig != null && zig.parameters.any { it.comptime }) {
                e.arguments.forEachIndexed { i, arg -> if (!zig.parameters[i].comptime) expression(arg) }
            } else super.expression(e)
            e.currentAllocation(at, ::allocation)
            when (e) {
                is Print, is ReadLine, is MonotonicNanos -> {
                    if (program.entry == null) throw CompilationError(
                        Diagnostic(Stage.IR, "hosted I/O and clock require a process main entry", at))
                    need("hosted-io", "process I/O")
                    if (e is ReadLine) {
                        need("process-input", "standard input", e.location)
                        allocation("UTF-8 decoding", e.location)
                    }
                }
                is ParallelInt -> {
                    if (scope != RegionKind.LOCAL || fn.worker) throw CompilationError(Diagnostic(
                        Stage.IR, "worker groups require a non-nested local context", e.location,
                    ))
                    need("workers", "parallelInt", e.location)
                    allocation("parallelInt results", e.location)
                    analyze(lookup.getValue(e.symbol), RegionKind.LOCAL, path)
                }
                is Synchronized -> {
                    need("monitors", "synchronized", e.location)
                    monitors.add(e.lock.type as RecordType)
                }
                is Shared -> {
                    need("shared", "GlobalMemory.${e.op}", e.location)
                    if (e.op.weak) need("weak-roots", "GlobalMemory.${e.op}", e.location)
                }
                is LocalGc -> need("local-gc", "LocalGC.${e.op}", e.location)
                is NewException -> {
                    if (e.format != null) {
                        need("sdk-diagnostics", "scalar exception arguments", at)
                        type(TextType, at)
                    }
                    e.cause?.let { need("exception-causes", "cause link", it.location) }
                }
                is ExceptionCause -> need("exception-causes", "read cause")
                is ExceptionMessage -> e.materializeAt?.let {
                    need("sdk-diagnostics", "formatted exception message", it)
                }
                is TextCall -> {
                    if (e.op == TextOp.PARSE) need("integer-parsing", e.op.name, e.location)
                    if (e.op == TextOp.DYNAMIC) need("erased-text", "Any.toString", e.location)
                }
                is Address -> if (!e.direct && e.storage !is Deref) {
                    if (inherited) direct.add(fn.symbol)
                    if (scope == RegionKind.MANUAL) allocation("borrow descriptor", e.location)
                }
                is Manual -> {
                    need("manual", e.op.name, e.location)
                    if (inherited && e.op == ManualOp.ATTACH) direct.add(fn.symbol)
                    if (scope == RegionKind.MANUAL && e.op == ManualOp.ATTACH) allocation("attach descriptor", e.location)
                }
                is Projected -> when (e.op) {
                    ZigOp.CALLBACK -> invoke(e.member)
                    ZigOp.CLOSURE -> {
                        if (scope !in setOf(RegionKind.LOCAL, RegionKind.GLOBAL)) throw CompilationError(
                            Diagnostic(Stage.IR, "ZigClosure needs a managed allocation scope", e.location))
                        for (capture in e.args) checkCapture((capture as Read).slot, e.location)
                        analyze(lookup.getValue(e.member), RegionKind.GLOBAL, path)
                    }
                    else -> Unit
                }
                is Call -> invoke(e.symbol)
                is VirtualCall -> e.targets.values.forEach(::invoke)
                is Raise -> need("exceptions", "throw")
                is Try -> need("exceptions", "try")
                else -> Unit
            }
        }
    }
}
