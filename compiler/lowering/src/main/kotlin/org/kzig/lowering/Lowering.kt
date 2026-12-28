@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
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

class Lowering(
    private val sources: Map<String, SourceInput>,
    dependencies: Map<String, Set<String>>,
    values: Set<String> = emptySet(),
    sdkBridges: Set<IrCall> = emptySet(),
    sdk: Sdk? = null,
) {
    private val modules = ModuleGraph(dependencies, sdkBridges, sdk)
    private val types = Types(sources, values, modules)
    private val exports = C_EXPORTS.map { FqName(it) }
    private val signatures = linkedMapOf<IrSimpleFunction, Function>()
    private val templates = mutableSetOf<IrSimpleFunction>()
    private val instances = linkedMapOf<Pair<IrSimpleFunction, List<KType>>, Function>()
    private val globals = mutableSetOf<String>()

    fun lower(input: List<IrFile>): Program {
        val files = input.sortedWith(compareBy(
            { sources.getValue(it.fileEntry.name).module }, { sources.getValue(it.fileEntry.name).path },
        ))
        types.collect(files)
        val names = types.allRecords().associate { it.name to it.source }.toMutableMap()
        for (file in files) {
            val source = sources.getValue(file.fileEntry.name)
            if (source.module == "<builtins>") continue
            for (declaration in file.declarations.sortedBy { it.startOffset }) {
                // Trusted SDK machine operations are lowered at the use site, never declared as C imports.
                if (source.module == STDLIB_MODULE && declaration is IrSimpleFunction &&
                    (declaration.isExternal || declaration.correspondingPropertySymbol?.owner?.backingField != null)) continue
                when {
                    declaration is IrClass -> {
                        if (declaration in types.declarations) {
                            for (method in declaration.declarations.filterIsInstance<IrSimpleFunction>()) {
                                if (method.isFakeOverride || method.origin == IrDeclarationOrigin.GENERATED_DATA_CLASS_MEMBER) continue
                                if (method.typeParameters.isNotEmpty()) source.fail(method, "generic methods not supported")
                                signatures[method] = declare(method, source)
                            }
                        }
                        continue
                    }
                    declaration is IrTypeAlias -> continue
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
                    continue
                }
                if (declaration.typeParameters.isNotEmpty()) {
                    if (declaration.isExternal || exports.any { declaration.hasAnnotation(it) }) {
                        source.fail(declaration, "generic functions require a concrete C wrapper")
                    }
                    templates.add(declaration)
                    continue
                }
                val signature = declare(declaration, source)
                if (signature.linkage != Linkage.INTERNAL) {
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
            if (signature.linkage == Linkage.INTERNAL) {
                val symbol = unique(signature.symbol, globals)
                signatures[fn] = signature.copy(symbol = symbol)
            }
        }
        val functions = mutableListOf<Function>()
        fun lowerBody(fn: IrSimpleFunction, signature: Function) {
            val source = sources.getValue(fn.file.fileEntry.name)
            functions += Body(source, fn, signature, signatures, modules, globals, types, ::instantiate, functions).lower()
        }
        signatures.forEach(::lowerBody)
        var i = 0
        while (i < instances.size) {
            val (key, signature) = instances.entries.elementAt(i++)
            types.typeArguments = key.first.typeParameters.zip(key.second).toMap()
            lowerBody(key.first, signature)
        }
        val records = types.allRecords()
        val erased = instances.keys.count { it.second.all { type -> type is DynamicType } }
        return Program(
            functions, records, types.usesSequences, types.usesDynamic, types.usesRefs, types.usesRegions, types.usesManual, types.usesText, types.dynamicTypes.toList(),
            exceptions = ThrowableTypes.builtins + types.exceptions,
            stats = SpecializationStats(instances.size - erased, erased, types.boxSites, types.virtualCalls),
        )
    }

    private fun instantiate(fn: IrSimpleFunction, supplied: List<KType>): Function? {
        if (fn !in templates) return null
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
        val args = supplied.mapIndexed { i, type ->
            val parameter = fn.typeParameters[i]
            val concreteBound = parameter.superTypes.any {
                val base = ((it as? IrSimpleType)?.classifier?.owner as? IrClass)?.fqNameWhenAvailable?.asString()
                base in storageClasses || base == "kotlin.Comparable"
            }
            if (parameter.isReified || parameter in stored || concreteBound) type else types.generalize(type)
        }
        val source = sources.getValue(fn.file.fileEntry.name)
        if (instances.size >= 256) source.fail(fn, "unbounded generic function expansion")
        return instances.getOrPut(fn to args) {
            val outer = types.typeArguments
            try {
                types.typeArguments = fn.typeParameters.zip(args).toMap()
                val signature = declare(fn, source)
                signature.copy(symbol = unique(signature.symbol, globals))
            } finally {
                types.typeArguments = outer
            }
        }
    }

    private fun declare(fn: IrSimpleFunction, source: SourceInput): Function {
        val entry = source.module == "main" && fn.parent is IrFile && fn.name.asString() == "main" && !fn.isExternal &&
            fn.parameters.all { it.kind == IrParameterKind.Regular } && exports.none { fn.hasAnnotation(it) }
        val linkage = when {
            entry -> Linkage.EXPORT
            fn.isExternal -> Linkage.EXTERNAL
            exports.any { fn.hasAnnotation(it) } -> Linkage.EXPORT
            else -> Linkage.INTERNAL
        }
        if (fn.isSuspend ||
            fn.parameters.any { it.kind != IrParameterKind.Regular &&
                !(it.kind in setOf(IrParameterKind.ExtensionReceiver, IrParameterKind.DispatchReceiver) && linkage == Linkage.INTERNAL) }
        ) source.fail(fn, "unsupported function signature ${fn.name}")
        val name = fn.name.asString()
        if (linkage != Linkage.INTERNAL && (name.startsWith("kzt_") || name.startsWith("kzig_trace_") || name.startsWith("kzig_last_trace_") ||
                name in setOf("kzig_last_error", "kzig_trace", "kzig_gc_event", "kzig_platform_allocator", "kzig_manual_allocator", "kzig_monitor_event", "kzig_input_event", "kzig_fail_worker_start"))
        ) source.fail(fn, "symbol '$name' is reserved by the kZig runtime")
        if (linkage != Linkage.INTERNAL && !name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
            source.fail(fn, "'$name' is not a portable C identifier")
        }
        val parameters = fn.parameters.map { p ->
            val local = when (p.kind) {
                IrParameterKind.ExtensionReceiver -> "receiver"
                IrParameterKind.DispatchReceiver -> "self"
                else -> p.name.asString()
            }
            val slot = Slot(local, types.resolve(p.type, source, p), source = source.at(p))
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
        val symbol = if (linkage == Linkage.INTERNAL) {
            val fqName = fn.fqNameWhenAvailable!!.asString().replace('.', '_')
            val suffix = parameters.joinToString("") { it.type.name.lowercase().take(1) }
            "kz_${fqName}__$suffix"
        } else if (entry) "kzt_app_main" else name
        val result = types.resolve(fn.returnType, source, fn)
        if (entry && parameters.isNotEmpty() && parameters.singleOrNull()?.type != SequenceType(TextType, SequenceKind.ARRAY)) {
            source.fail(fn, "process main expects no parameters or a single Array<String>")
        }
        if (entry && result !in setOf(Scalar.INT, Scalar.UNIT)) source.fail(fn, "process main must return Unit or Int")
        return Function(symbol, linkage, parameters, result, source.at(fn), emptyList(), entry = entry,
            sourceName = fn.fqNameWhenAvailable?.asString() ?: name,
            noEscape = fn.hasAnnotation(FqName("kzig.NoEscape")),
            isolated = fn.hasAnnotation(FqName("kzig.Isolated")),
        )
    }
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
