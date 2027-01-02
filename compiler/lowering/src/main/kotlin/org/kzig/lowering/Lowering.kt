@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.FqName
import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function

private val storageClasses = iteratorInterfaces + setOf(
    "kotlin.Array", "kotlin.collections.MutableList", "kotlin.collections.MutableCollection",
    "kotlin.collections.List", "kotlin.collections.Collection", "kotlin.collections.Iterable",
    "kotlin.collections.ArrayList", "java.util.ArrayList",
)

private fun IrType.zigKey(): String {
    val owner = (this as? IrSimpleType)?.classifier?.owner
    if (owner is IrTypeParameter) return owner.name.asString()
    val base = classFqName?.asString() ?: "?"
    val parameters = (this as? IrSimpleType)?.arguments.orEmpty()
    val args = if (parameters.isEmpty()) "" else parameters.joinToString(",", "<", ">") { it.typeOrNull?.zigKey() ?: "*" }
    return base + args + if (isNullable()) "?" else ""
}

class Lowering @JvmOverloads constructor(
    private val sources: Map<String, SourceInput>,
    dependencies: Map<String, Set<String>>,
    values: Set<String> = emptySet(),
    sdkBridges: Set<IrCall> = emptySet(),
    sdk: Sdk? = null,
    private val trackDependencies: Boolean = true,
    private val dependencyProfile: DependencyProfile? = null,
    private val analyzeRegions: Boolean = false,
    private val regionProfile: DependencyProfile? = null,
    private val partialSpecialization: Boolean = false,
    private val zigHeaders: Map<SourceInput, ZigHeader> = emptyMap(),
    private val zigExports: Set<String> = emptySet(),
    private val zigSpecializations: Map<String, List<List<String>>> = emptyMap(),
    private val zigCalls: Map<String, List<List<String>>> = emptyMap(),
) {
    private val modules = ModuleGraph(dependencies, sdkBridges, sdk, zigHeaders)
    private val types = Types(sources, values, modules, zigExports)
    private val exports = C_EXPORTS.map { FqName(it) }
    private val signatures = linkedMapOf<IrSimpleFunction, LogicalFunction>()
    private val templates = mutableSetOf<IrSimpleFunction>()
    private val memberTemplates = mutableSetOf<IrSimpleFunction>()
    private val instances = linkedMapOf<Pair<IrSimpleFunction, List<KType>>, LogicalFunction>()
    private val pending = ArrayDeque<Pair<IrSimpleFunction, List<KType>>>()
    private val paths = mutableMapOf<String, List<Expansion<IrSimpleFunction>>>()
    private var expanding = emptyList<Expansion<IrSimpleFunction>>()
    private val globals = mutableSetOf<String>()

    fun lower(input: List<IrFile>, plan: (List<RecordType>, List<FunctionCandidate>, List<GenericUse>?) -> FunctionGroups): Program {
        val files = input.sortedWith(compareBy(
            { sources.getValue(it.fileEntry.name).module }, { sources.getValue(it.fileEntry.name).path },
        ))
        types.collect(files)
        val regions = analyzeRegions || partialSpecialization
        val dependencies = if (types.rules.hasFunctions) DependencyCollector(types, dependencyProfile, regions, regionProfile, partialSpecialization).also {
            if (dependencyProfile == null) it.collect() else dependencyProfile.measure(it::collect)
        } else null
        val names = types.allRecords().associate { it.name to it.source }.toMutableMap()
        for (file in files) {
            val source = sources.getValue(file.fileEntry.name)
            val header = zigHeaders[source]
            if (header != null) {
                for (fn in file.declarations.filterIsInstance<IrSimpleFunction>()) {
                    val name = fn.fqNameWhenAvailable?.asString()?.removePrefix("kzig.stdlib.")
                    val args = fn.parameters.joinToString(",", "(", ")") {
                        (if (it.kind == IrParameterKind.ExtensionReceiver) "this:" else "") + it.type.zigKey()
                    }
                    val key = "$name$args:${fn.returnType.zigKey()}"
                    val target = header.targets[key] ?: source.fail(fn, "unrecognized Zig signature $key")
                    modules.zigTargets[fn] = target
                    if (target is ZigImport) {
                        if (fn.typeParameters.isEmpty()) signatures[fn] = declare(fn, source)
                        else templates.add(fn)
                    }
                }
                continue
            }
            if (source.module == "<builtins>") continue
            for (declaration in file.declarations.sortedBy { it.startOffset }) {
                // Trusted SDK machine operations are lowered at the use site, never declared as C imports.
                if (source.module == STDLIB_MODULE && declaration is IrSimpleFunction &&
                    (declaration.isExternal || declaration.correspondingPropertySymbol?.owner?.backingField != null)) continue
                when {
                    declaration is IrClass -> {
                        if (declaration in types.declarations || declaration.typeParameters.isNotEmpty() &&
                            source.module == "main" && file.packageFqName.asString() in zigExports) {
                            for (method in declaration.explicitMethods()) {
                                if (method.typeParameters.isNotEmpty() || declaration.typeParameters.isNotEmpty()) {
                                    if (method.typeParameters.isNotEmpty()) types.rules.declare(method, source)
                                    types.checkTemplate(method)
                                    memberTemplates += method
                                } else signatures[method] = declare(method, source)
                            }
                        }
                        continue
                    }
                    declaration is IrTypeAlias -> continue
                    declaration is IrProperty && source.module == "main" && file.packageFqName.asString() in zigExports -> {
                        if (declaration.isDelegated || declaration.isLateinit)
                            source.fail(declaration, "unsupported deferred package property")
                        val getter = declaration.getter ?: source.fail(declaration, "package property requires a getter")
                        if (getter.parameters.isNotEmpty()) source.fail(declaration, "extension properties need a named function")
                        for (access in listOfNotNull(getter, declaration.setter)) signatures[access] = declare(access, source)
                        declaration.backingField?.let { storage ->
                            val kind = types.resolve(storage.type, source, storage)
                            if (storage.initializer?.expression !is IrConst ||
                                (kind !is Scalar && !(kind == TextType && !declaration.isVar)))
                                source.fail(declaration, "package storage requires a scalar literal or an immutable string literal")
                            val key = unique("kz_global_${declaration.name}", globals)
                            types.packageFields[declaration] = Slot(key, kind, declaration.isVar, source.at(declaration))
                        }
                        continue
                    }
                    declaration is IrProperty && declaration.isConst -> continue
                    declaration !is IrSimpleFunction -> source.fail(declaration, "unsupported top-level declaration")
                }
                if (declaration.expandsAtCallSite()) {
                    if (declaration.isExternal || exports.any { declaration.hasAnnotation(it) }) {
                        source.fail(declaration, "allocation scopes and inline callbacks require a concrete C wrapper")
                    }
                    if (declaration.isSuspend || declaration.parameters.any { it.isNoinline }) {
                        source.fail(declaration, "inline callbacks cannot be noinline or suspend")
                    }
                    types.checkTemplate(declaration)
                    continue
                }
                if (declaration.typeParameters.isNotEmpty()) {
                    if (declaration.isExternal || exports.any { declaration.hasAnnotation(it) }) {
                        source.fail(declaration, "generic functions require a concrete C wrapper")
                    }
                    types.checkTemplate(declaration)
                    templates.add(declaration)
                    continue
                }
                val signature = declare(declaration, source)
                if (signature.linkage.cAbi) {
                    val previous = names.put(signature.symbol, signature.location)
                    if (previous != null) throw CompilationError(Diagnostic(
                        Stage.IR, "duplicate C symbol '${signature.symbol}'", signature.location, related = listOf(previous),
                    ))
                }
                signatures[declaration] = signature
            }
        }
        // Public names are fixed. Private names can be disambiguated in deterministic file order.
        globals.addAll(names.keys)
        for ((fn, signature) in signatures) {
            if (!signature.linkage.cAbi) {
                val symbol = unique(signature.symbol, globals)
                signatures[fn] = signature.copy(symbol = symbol)
            }
        }
        val functions = mutableListOf<Function>()
        var slices = emptyMap<String, List<ScalarSlice>>()
        val scalarEdges = if (partialSpecialization) mutableMapOf<String, List<String>>() else null
        fun lowerBody(fn: IrSimpleFunction, signature: LogicalFunction) {
            val source = sources.getValue(fn.file.fileEntry.name)
            val binding = if (trackDependencies && signature.instance != null) dependencies?.bind(fn, signature.symbol) else null
            functions += Body(source, fn, signature, signatures, modules, globals, types, ::instantiate, functions,
                dependencies = binding, slices = slices[signature.symbol].orEmpty()).lower()
        }
        val packageFields = types.packageFields.map { (property, slot) ->
            val getter = requireNotNull(property.getter)
            val source = sources.getValue(getter.file.fileEntry.name)
            val body = Body(source, getter, signatures.getValue(getter), signatures, modules, globals, types, ::instantiate, functions)
            Let(slot, body.expression(property.backingField!!.initializer!!.expression))
        }
        val kotlinModules = KotlinExports(files, sources, types, signatures, globals, functions,
            zigSpecializations, zigCalls, ::specializeEntry) { fn, signature, erasedTarget ->
            Body(sources.getValue(fn.file.fileEntry.name), fn, signature, signatures, modules, globals,
                types, ::instantiate, functions).lower(erasedTarget)
        }.build(zigExports)
        types.typeArguments = emptyMap()
        signatures.forEach(::lowerBody)
        val candidates = mutableListOf<FunctionCandidate>()
        val deferred = mutableListOf<Pair<IrSimpleFunction, List<KType>>>()
        val order = mutableMapOf<String, Int>()
        var conservative = 0
        var built = 0
        fun enter(key: Pair<IrSimpleFunction, List<KType>>): LogicalFunction {
            val signature = instances.getValue(key)
            expanding = paths[signature.symbol].orEmpty()
            types.typeArguments = key.first.formals().zip(key.second).toMap()
            return signature
        }
        fun materialize(key: Pair<IrSimpleFunction, List<KType>>) {
            val signature = enter(key)
            if (signature.instance != null) built++
            lowerBody(key.first, signature)
            paths.remove(signature.symbol)
        }

        // Discover logical signatures, including nested calls that would be
        // invisible if only the representative's body were ever visited.
        val start = functions.size
        while (pending.isNotEmpty()) {
            val singles = mutableListOf<Pair<IrSimpleFunction, List<KType>>>()
            while (pending.isNotEmpty()) {
                val key = pending.removeFirst()
                val fn = key.first
                val signature = enter(key)
                order[signature.symbol] = order.size
                val logical = signature.takeIf { it.instance != null }
                val recipe = if (logical == null) null else dependencies?.recipe(fn)
                if (logical == null || dependencies == null || recipe == null || recipe.open && recipe.readPath == null) {
                    singles += key
                    continue
                }
                val source = sources.getValue(fn.file.fileEntry.name)
                for ((node, type) in recipe.storage) types.resolve(type, source, node)
                val targets = recipe.calls.map { node ->
                    val supplied = node.typeArguments.map {
                        types.resolve(it ?: source.fail(node, "expected a concrete type"), source, node)
                    }
                    val target = instantiate(node.symbol.owner, supplied, node, source)
                        ?: source.fail(node, "missing template target")
                    target.symbol
                }
                if (targets.isNotEmpty()) scalarEdges?.put(signature.symbol, targets)
                if (!recipe.transport && recipe.readPath == null) {
                    // A closed singleton can have a reusable scalar subregion
                    // even when a typed method prevents whole-function sharing.
                    if (partialSpecialization && recipe.storage.isEmpty() && dependencies.mayDefer(fn)) {
                        conservative++
                        deferred += key
                        continue
                    }
                    singles += key
                    continue
                }
                candidates += FunctionCandidate(logical, dependencies.template(fn), targets, recipe.readPath)
                deferred += key
            }
            if (singles.isNotEmpty()) {
                plan(types.allRecords(), emptyList(), null)
                for (key in singles) {
                    if (instances.getValue(key).instance != null) conservative++
                    materialize(key)
                }
            }
        }
        val uses = types.rules.observations()
        val layout = plan(types.allRecords(), candidates, uses)
        if (regions && dependencies != null) {
            slices = dependencies.collectRegions(full = analyzeRegions) {
                regionImplementations(functions, instances, deferred, scalarEdges.orEmpty())
            }
        }
        for (key in deferred) {
            val signature = instances.getValue(key)
            if (signature.implementation == signature.symbol) materialize(key)
        }
        check(pending.isEmpty() && layout.records.size == types.allRecords().size) {
            "incomplete generic signature discovery"
        }
        // Preserve declaration order independently of when a group became ready.
        functions.subList(start, functions.size).sortBy { order[it.symbol] ?: Int.MAX_VALUE }
        val symbols = instances.values.filter { it.instance != null }.associateBy { it.symbol }
        val aliases = symbols.values.filter { it.implementation != it.symbol }.associate { it.symbol to it.implementation }
        val bodies = if (aliases.isEmpty()) functions else functions.map { fn ->
            if (fn.calls.none { it in aliases }) fn else fn.copy(
                calls = fn.calls.mapTo(linkedSetOf()) { aliases[it] ?: it })
        }
        val logicals = uses.mapNotNull { use ->
            val logical = symbols[use.symbol] ?: return@mapNotNull null
            if (logical.instance === use) logical else logical.copy(instance = use).also { it.bind(logical.implementation) }
        }
        check(built == symbols.size - aliases.size)
        val erased = instances.keys.count { it.second.all { type -> type is DynamicType } }
        return Program(
            bodies, layout.records, types.usesSequences, types.usesDynamic, types.usesRefs, types.usesRegions, types.usesManual, types.usesText, types.dynamicTypes.toList(),
            exceptions = ThrowableTypes.builtins + types.exceptions,
            stats = SpecializationStats(instances.size - erased, erased, types.boxSites, types.virtualCalls),
            genericUses = uses, logicalFunctions = logicals, implementations = aliases, fieldReaders = layout.readers,
            instantiations = InstantiationStats(symbols.size, built, conservative),
            extractedRegions = if (partialSpecialization) bodies.mapNotNull { it.extracted } else null,
            dependencyPlan = if (trackDependencies) dependencies?.plan() else null,
            kotlinModules = kotlinModules, packageFields = packageFields,
        )
    }

    private fun IrSimpleFunction.formals() = (parent as? IrClass)?.typeParameters.orEmpty() + typeParameters

    /** Zig needs the nominal signature of each exported specialization even
     * when a Kotlin call could reuse a layout-equivalent implementation. */
    private fun specializeEntry(fn: IrSimpleFunction, args: List<KType>): LogicalFunction {
        if (args.isEmpty()) return signatures.getValue(fn)
        val source = sources.getValue(fn.file.fileEntry.name)
        val formals = fn.formals()
        if (args.size != formals.size) source.fail(fn, "invalid specialization of ${fn.name}")
        if (fn.typeParameters.isNotEmpty()) {
            val own = args.takeLast(fn.typeParameters.size)
            types.rules.use(fn, own, source.at(fn), List(own.size) { null }, types.typeArguments)
        }
        val physical = types.erasedArguments(formals, args)
        val key = fn to physical
        return instances.getOrPut(key) {
            val previous = types.typeArguments
            try {
                types.typeArguments = formals.zip(physical).toMap()
                val raw = declare(fn, source)
                pending.addLast(key)
                raw.copy(symbol = unique(raw.symbol, globals))
            } finally {
                types.typeArguments = previous
            }
        }
    }

    private fun instantiate(fn: IrSimpleFunction, supplied: List<KType>, node: IrCall, caller: SourceInput): LogicalFunction? {
        if (fn in memberTemplates) {
            val owner = fn.parent as IrClass
            val instance = if (owner.typeParameters.isEmpty()) emptyList() else {
                val receiver = node.arguments.firstOrNull() ?: caller.fail(node, "expected a receiver for ${fn.name}")
                val record = types.resolve(receiver.type, caller, receiver) as? RecordType
                    ?: caller.fail(node, "expected a concrete receiver for ${fn.name}")
                record.arguments
            }
            val args = instance + supplied
            val key = fn to types.erasedArguments(fn.formals(), args)
            if (key in instances) return specializeEntry(fn, args)
            val receiver = node.arguments.firstOrNull()?.type as? IrSimpleType
            val inputs = if (instance.isEmpty()) emptyList() else receiver?.arguments?.map { it.typeOrNull }.orEmpty()
            val step = expansion(fn, args, inputs + node.typeArguments, expanding, caller, node)
            return specializeEntry(fn, args).also { paths[it.symbol] = expanding + step }
        }
        if (fn !in templates) return null
        val zig = modules.zigTargets[fn] as? ZigImport
        val imported = zig?.specialize(supplied, caller, node)
        val use = if (zig == null) types.rules.use(fn, supplied, caller.at(node), node.typeArguments, types.typeArguments) else null
        // A type parameter inside Array<T> (including Array<out T>) controls
        // storage stride and tracing. An erased Any slot can have a different
        // representation even when T is a reference.
        val bounds = fn.typeParameters.flatMap { it.superTypes }
        val stored = (fn.parameters.map { it.type } + fn.returnType + bounds).mapNotNull { type ->
            val simple = type as? IrSimpleType ?: return@mapNotNull null
            val owner = simple.classifier.owner as? IrClass ?: return@mapNotNull null
            if (owner.fqNameWhenAvailable?.asString() !in storageClasses) return@mapNotNull null
            val arg = simple.arguments.singleOrNull() as? IrTypeProjection
            (arg?.type as? IrSimpleType)?.classifier?.owner as? IrTypeParameter
        }.toSet()
        val args = if (zig != null) supplied else supplied.mapIndexed { i, type ->
            val parameter = fn.typeParameters[i]
            val concreteBound = parameter.superTypes.any {
                val base = ((it as? IrSimpleType)?.classifier?.owner as? IrClass)?.fqNameWhenAvailable?.asString()
                base in storageClasses || base == "kotlin.Comparable"
            }
            // The requested ABI is part of the logical signature. Explicit
            // erasure must already be visible at the caller's conversion site.
            when (use?.declaration?.parameters?.get(i)?.policy) {
                RepresentationPolicy.ERASED -> ANY.also { types.usesDynamic = true }
                RepresentationPolicy.SPECIALIZED, RepresentationPolicy.AUTO -> type
                null -> if (parameter.isReified || parameter in stored || concreteBound) type else types.generalize(type)
            }
        }
        val source = sources.getValue(fn.file.fileEntry.name)
        return instances.getOrPut(fn to args) {
            val step = expansion(fn, args, node.typeArguments, expanding, caller, node)
            val outer = types.typeArguments
            try {
                types.typeArguments = fn.typeParameters.zip(args).toMap()
                val signature = declare(fn, source, imported)
                val symbol = unique(signature.symbol, globals)
                val key = fn to args
                paths[symbol] = expanding + step
                pending.addLast(key)
                signature.copy(symbol = symbol, instance = use, arguments = args)
            } finally {
                types.typeArguments = outer
            }
        }.also { use?.symbol = it.symbol }
    }

    private fun declare(
        fn: IrSimpleFunction, source: SourceInput, zig: ZigImport? = modules.zigTargets[fn] as? ZigImport,
    ): LogicalFunction {
        val entry = source.module == "main" && fn.parent is IrFile && fn.name.asString() == "main" && !fn.isExternal && fn !in modules.zigTargets &&
            fn.parameters.all { it.kind == IrParameterKind.Regular } && exports.none { fn.hasAnnotation(it) }
        val linkage = when {
            zig != null -> Linkage.ZIG
            entry -> Linkage.EXPORT
            fn.isExternal -> Linkage.EXTERNAL
            exports.any { fn.hasAnnotation(it) } -> Linkage.EXPORT
            else -> Linkage.INTERNAL
        }
        if (fn.isSuspend ||
            fn.parameters.any { it.kind != IrParameterKind.Regular &&
                !(linkage == Linkage.ZIG && it.kind == IrParameterKind.ExtensionReceiver) &&
                !(it.kind in setOf(IrParameterKind.ExtensionReceiver, IrParameterKind.DispatchReceiver) && linkage == Linkage.INTERNAL) }
        ) source.fail(fn, "unsupported function signature ${fn.name}")
        val name = fn.name.asString()
        if (linkage.cAbi && (name.startsWith("kzt_") || name.startsWith("kzig_trace_") || name.startsWith("kzig_last_trace_") ||
                name in setOf("kzig_last_error", "kzig_trace", "kzig_gc_event", "kzig_platform_allocator", "kzig_manual_allocator", "kzig_monitor_event", "kzig_input_event", "kzig_fail_worker_start"))
        ) source.fail(fn, "symbol '$name' is reserved by the kZig runtime")
        if (linkage.cAbi && !name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
            source.fail(fn, "'$name' is not a portable C identifier")
        }
        val inputs = if (zig?.specialization != null) fn.parameters.dropLast(1) else fn.parameters
        val parameters = inputs.mapIndexed { index, p ->
            val local = when (p.kind) {
                IrParameterKind.ExtensionReceiver -> "receiver"
                IrParameterKind.DispatchReceiver -> "self"
                else -> p.name.asString()
            }
            val slot = Slot(local, types.resolve(p.type, source, p), source = source.at(p))
            checkNativeStorage(slot.type, source, p)
            if (zig != null) {
                val param = zig.parameters[index]
                slot.readOnly = param.carriesStorage && !param.writable
            }
            if (p.hasAnnotation(FqName("kzig.CBuffer"))) {
                if (linkage != Linkage.EXTERNAL || (slot.type as? SequenceType)?.kind != SequenceKind.ARRAY) {
                    source.fail(p, "@CBuffer needs a fixed array parameter on an external function")
                }
                if (!fn.hasAnnotation(FqName("kzig.NoEscape")) && !fn.hasAnnotation(FqName("kzig.Isolated"))) {
                    source.fail(p, "@CBuffer requires an @NoEscape or @Isolated native contract")
                }
                val projection = (p.type as? IrSimpleType)?.arguments?.singleOrNull() as? IrTypeProjection
                if (projection?.variance == Variance.IN_VARIANCE ||
                    projection?.variance == Variance.OUT_VARIANCE && !p.hasAnnotation(FqName("kzig.CReadOnly"))) {
                    source.fail(p, "projected C buffers require Array<out T> with @CReadOnly or an invariant array")
                }
                slot.cBuffer = true
            }
            if (p.hasAnnotation(FqName("kzig.CReadOnly"))) {
                if ((!slot.cBuffer && (slot.type as? RefType)?.kind != RefKind.SELF_HOST) || linkage == Linkage.INTERNAL) {
                    source.fail(p, "@CReadOnly is only supported on borrowed C pointer parameters")
                }
                slot.readOnly = true
            }
            slot
        }
        val symbol = if (!linkage.cAbi) {
            val fqName = fn.fqNameWhenAvailable!!.asString().replace('.', '_')
            val suffix = parameters.joinToString("") { it.type.name.lowercase().take(1) }
            "kz_${fqName}__$suffix"
        } else if (entry) "kzt_app_main" else name
        val result = types.resolve(fn.returnType, source, fn)
        if (entry && parameters.isNotEmpty() && parameters.singleOrNull()?.type != SequenceType(TextType, SequenceKind.ARRAY)) {
            source.fail(fn, "process main expects no parameters or a single Array<String>")
        }
        if (entry && result !in setOf(Scalar.INT, Scalar.UNIT)) source.fail(fn, "process main must return Unit or Int")
        checkNativeStorage(result, source, fn)
        val native = zig?.withTransfers(parameters, result, source, fn)
        return LogicalFunction(symbol, linkage, parameters, result, zig?.location ?: source.at(fn), entry = entry,
            sourceName = fn.fqNameWhenAvailable?.asString() ?: name,
            zigImport = native, noEscape = native?.hasStorage == true || fn.hasAnnotation(FqName("kzig.NoEscape")),
            isolated = zig?.bundled == true || fn.hasAnnotation(FqName("kzig.Isolated")),
            constraints = types.constraints(fn),
        )
    }
}

/** Keep the declaring location of an interface constraint on every override.
 * Use resolved annotations so imports and user-defined names cannot change the rules. */
internal fun Types.constraints(fn: IrSimpleFunction): List<ConstraintSite> {
    val sites = mutableListOf<ConstraintSite>()
    val seen = mutableSetOf<IrSimpleFunction>()
    fun collect(method: IrSimpleFunction) {
        if (!seen.add(method)) return
        val src = sourceOf(method) ?: return
        for (kind in EffectConstraint.entries) {
            val annotation = method.getAnnotation(FqName("kzig.${kind.annotation}")) ?: continue
            val name = method.fqNameWhenAvailable?.asString() ?: method.name.asString()
            sites += ConstraintSite(kind, name, src.at(if (annotation.startOffset >= 0) annotation else method))
        }
        method.overriddenSymbols.forEach { collect(it.owner) }
    }
    collect(fn)
    return sites
}

internal fun unique(raw: String, used: MutableSet<String>): String {
    val safe = if (raw.startsWith("kzt_") || raw.startsWith('<')) "v_${raw.trim('<', '>')}" else raw
    if (used.add(safe)) return safe
    var i = 1
    while (!used.add("${safe}_$i")) i++
    return "${safe}_$i"
}

internal fun SourceInput.at(node: IrElement): SourceSpan {
    val start = node.startOffset.coerceIn(0, text.length)
    return span(start, node.endOffset.coerceIn(start, text.length))
}

internal fun SourceInput.fail(node: IrElement, message: String): Nothing =
    throw CompilationError(Diagnostic(Stage.IR, message, at(node)))
