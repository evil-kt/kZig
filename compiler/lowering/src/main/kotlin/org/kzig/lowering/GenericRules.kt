@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.name.FqName
import org.kzig.core.*
import org.kzig.ir.*

/** A reference ends the size graph, but its type argument can still grow.
 * Trace actual substitutions along the active instantiation chain. A larger
 * constant from a different field is not a recurrence. */
internal class Expansion<D : IrDeclarationWithName>(
    val declaration: D, val args: List<KType>, val inputs: List<Set<Int>>,
)

internal fun <D : IrDeclarationWithName> expansion(
    decl: D, args: List<KType>, supplied: List<IrType?>, chain: List<Expansion<D>>,
    source: SourceInput, at: org.jetbrains.kotlin.ir.IrElement,
): Expansion<D> {
    if (chain.size >= 256) source.fail(at, "generic dependency depth exceeds the compiler resource budget (256) at ${decl.name}")
    fun contains(parent: KType, child: KType): Boolean = when (parent) {
        child -> true
        is RecordType -> parent.arguments.any { contains(it, child) }
        is RefType -> contains(parent.value, child)
        is OptionalType -> contains(parent.payload, child)
        is SequenceType -> contains(parent.element, child)
        else -> false
    }
    val parent = chain.lastOrNull() ?: return Expansion(decl, args, List(args.size) { emptySet() })
    val own = (parent.declaration as IrTypeParametersContainer).typeParameters
    val formals = if (parent.declaration is IrSimpleFunction && parent.args.size > own.size)
        (parent.declaration.parent as? IrClass)?.typeParameters.orEmpty() + own else own
    fun mentions(t: IrType?, p: IrTypeParameter): Boolean = t?.classifierOrNull == p.symbol ||
        (t as? IrSimpleType)?.arguments?.any { mentions(it.typeOrNull, p) } == true
    val next = Expansion(decl, args, args.indices.map { i ->
        formals.indices.filterTo(mutableSetOf()) { j ->
            mentions(supplied[i], formals[j]) && contains(args[i], parent.args[j])
        }
    })
    for (i in args.indices) {
        var indices = setOf(i)
        var current = next
        for (prior in chain.asReversed()) {
            indices = indices.flatMapTo(mutableSetOf()) { current.inputs[it] }
            if (indices.isEmpty()) break
            if (prior.declaration === decl && i in indices) {
                // Nullable lifting alone stabilizes at T?, even for T??.
                val outer = (args[i] as? OptionalType)?.payload ?: args[i]
                val inner = prior.args[i]
                if (outer != inner && contains(outer, inner)) {
                    val kind = if (decl is IrClass) "record" else "function"
                    source.fail(at, "unbounded generic $kind expansion at ${decl.name}.${(decl as IrTypeParametersContainer).typeParameters[i].name}: " +
                        "${inner.describeType()} -> ${args[i].describeType()}")
                }
            }
            current = prior
        }
    }
    return next
}

private fun IrAnnotationContainer.marker(name: String) = getAnnotation(FqName("kzig.$name"))
internal fun IrAnnotationContainer.marked(name: String) = marker(name) != null

private fun IrAnnotationContainer.number(name: String, source: SourceInput, default: Int? = null): Int? {
    val annotation = marker(name) ?: return null
    val arg = annotation.arguments.firstOrNull() ?: return default ?: source.fail(annotation, "missing @$name argument")
    return (arg as? IrConst)?.value as? Int ?: source.fail(arg, "@$name requires a constant Int")
}

internal fun IrDeclaration.limits(source: SourceInput): StorageBounds {
    val min = number("MinSize", source)
    val max = number("MaxSize", source)
    val align = number("MaxAlign", source)
    if (min != null && min < 0 || max != null && max < 1 || min != null && max != null && min > max) {
        source.fail(this, "inconsistent @MinSize/@MaxSize bounds")
    }
    if (align != null && (align <= 0 || align.countOneBits() != 1)) source.fail(this, "@MaxAlign requires a positive power of two")
    return StorageBounds(min, max, align)
}

private fun IrClass.lineage(): Set<IrClass> {
    val result = linkedSetOf<IrClass>()
    fun visit(c: IrClass) {
        if (result.add(c)) c.superTypes.forEach { it.classOrNull?.owner?.let(::visit) }
    }
    visit(this)
    return result
}

private fun IrClass.isValueInterface() = kind == ClassKind.INTERFACE && lineage().any { it.marked("ValueInterface") }
private fun IrClass.fullName() = fqNameWhenAvailable?.asString() ?: name.asString()

/** Resolved K2 symbols are the authority, including imports, aliases and KLIB
 * reads. SDK declarations are supplied by the isolated, trusted Core build. */
internal class GenericRules(private val values: Set<String>) {
    private val declarations = mutableMapOf<IrDeclarationWithName, GenericDeclaration>()
    val hasFunctions get() = declarations.keys.any { it is IrSimpleFunction }
    fun functions() = declarations.filterKeys { it is IrSimpleFunction }
    private val lowerTypes = mutableMapOf<TypeParameter, IrClass>()
    private val uses = linkedMapOf<Pair<GenericDeclaration, List<KType>>, GenericUse>()
    private data class Binding(val index: Int, val nullable: Boolean) {
        fun apply(arguments: List<KType>): KType {
            val t = arguments[index]
            if (!nullable || t is OptionalType || t is DynamicType || t is RecordType && t.identity) return t
            if (t is RefType) return t.copy(nullable = true)
            return OptionalType(t)
        }
    }
    private data class Forward(
        val target: IrDeclarationWithName,
        val physical: GenericUse,
        val binding: Map<Int, Binding>,
        val context: List<KType?>,
    )
    private val edges = mutableMapOf<GenericDeclaration,MutableList<Forward>>()

    /** An erased body is lowered once, yet every source argument that reaches
     * it must meet the bounds of the nested calls. Substitute those arguments
     * to a fixed point without exposing the ABI's Any slot as a source type. */
    fun observations(): List<GenericUse> {
        val pending = ArrayDeque(uses.values)
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            for (edge in edges[parent.declaration].orEmpty()) {
                if (edge.context.indices.any {
                    val value = edge.context[it]
                    value != null && value != ANY && value != parent.arguments[it]
                }) continue
                val actual = edge.physical.arguments.mapIndexed { i, type ->
                    edge.binding[i]?.apply(parent.arguments) ?: type
                }
                val key = edge.physical.declaration to actual
                if (key in uses) continue
                val use = observe(edge.target, edge.physical.declaration, actual, edge.physical.at)
                use.record = edge.physical.record
                use.symbol = edge.physical.symbol
                pending.addLast(use)
            }
        }
        return uses.values.toList()
    }

    private fun IrClass.isValueRecord() = kind == ClassKind.CLASS && !marked("IdentityClass") &&
        (isData || isValue || fullName() in values) && (!fullName().startsWith("kotlin.") || fullName() == "kotlin.Pair")

    private fun upperBounds(p: IrTypeParameter, seen: Set<IrTypeParameter> = emptySet()): List<IrClass> {
        if (p in seen) return emptyList()
        return p.superTypes.flatMap { t ->
            val parent = t.classifierOrNull?.owner
            when (parent) {
                is IrTypeParameter -> upperBounds(parent, seen + p)
                is IrClass -> listOf(parent)
                else -> emptyList()
            }
        }.distinct()
    }

    fun declare(decl: IrDeclarationWithName, source: SourceInput) {
        if (source.module == STDLIB_MODULE || source.module == "<builtins>") return
        val params = (decl as? IrTypeParametersContainer)?.typeParameters.orEmpty()
        val limitMarker = decl.marker("SpecializationLimit")
        if (params.isEmpty()) {
            if (limitMarker != null) source.fail(decl, "@SpecializationLimit requires a generic declaration")
            return
        }
        val limit = decl.number("SpecializationLimit", source) ?: 32
        if (limit <= 0) source.fail(decl, "@SpecializationLimit requires a positive count")
        val strict = (limitMarker?.arguments?.getOrNull(1) as? IrConst)?.value == true
        val name = decl.fqNameWhenAvailable?.asString() ?: decl.name.asString()
        val bounds = params.map { p ->
            val upper = upperBounds(p)
            if (upper.none { it.fullName() != "kotlin.Any" } && !p.marked("AllowAnyBound")) {
                source.fail(p, "$name.${p.name} has universal upper bound Any/Any?, specify an upper bound or mark @AllowAnyBound")
            }
            val lower = p.marker("LowerBound")?.let {
                ((it.arguments.firstOrNull() as? IrClassReference)?.symbol?.owner as? IrClass)
                    ?: source.fail(p, "@LowerBound requires a class literal")
            }
            if (lower != null && lower.fullName() != "kotlin.Nothing" &&
                upper.any { it.fullName() != "kotlin.Any" && it !in lower.lineage() }) {
                source.fail(p, "@LowerBound(${lower.fullName()}) exceeds upper bound of $name.${p.name}")
            }
            if (p.marked("Erased") && (p.marked("Specialized") || p.isReified)) {
                source.fail(p, "@Erased conflicts with @Specialized or reified")
            }
            if (p.marked("Erased")) {
                if (decl is IrSimpleFunction && decl.expandsAtCallSite()) {
                    source.fail(p, "@Erased requires a function body independent of inline callbacks and scope tokens")
                }
                fun nested(type: IrType, indirect: Boolean = false): Boolean {
                    if (type.classifierOrNull == p.symbol) return indirect
                    return (type as? IrSimpleType)?.arguments?.any {
                        it.typeOrNull?.let { child -> nested(child, true) } == true
                    } == true
                }
                val storage = when (decl) {
                    is IrSimpleFunction -> decl.parameters.map { it.type } + decl.returnType
                    is IrClass -> decl.declarations.filterIsInstance<IrProperty>().mapNotNull { it.backingField?.type }
                    else -> emptyList()
                }
                if (storage.any { nested(it) } || upper.any { it.fullName() == "kotlin.Comparable" }) {
                    source.fail(p, "@Erased cannot preserve type-dependent storage for $name.${p.name}")
                }
            }
            if (p.marked("IdentityOnly") && (p.marked("ValueOnly") || p.marked("CStructOnly") || upper.any { it.isValueInterface() })) {
                source.fail(p, "conflicting value/identity constraints on $name.${p.name}")
            }
            val policy = when {
                p.marked("Erased") -> RepresentationPolicy.ERASED
                p.marked("Specialized") -> RepresentationPolicy.SPECIALIZED
                else -> RepresentationPolicy.AUTO
            }
            val parameter = TypeParameter(p.name.asString(), p.superTypes.map { it.render() },
                lower?.fullName(), p.limits(source), policy, p.marked("CStructOnly"), source.at(p))
            if (lower != null) lowerTypes[parameter] = lower
            parameter
        }
        declarations[decl] = GenericDeclaration(name, source.at(decl), bounds, SpecializationLimit(limit,strict), decl is IrSimpleFunction)
    }

    fun checkClass(klass: IrClass, source: SourceInput) {
        if (source.module == STDLIB_MODULE) return
        if (klass.marked("ValueInterface") && klass.kind != ClassKind.INTERFACE) {
            source.fail(klass, "@ValueInterface requires an interface")
        }
        if (!klass.isValueRecord() && klass.kind != ClassKind.INTERFACE) {
            val bound = klass.lineage().firstOrNull { it.marked("ValueInterface") }
            if (bound != null) source.fail(klass, "${klass.name} must be a value class to implement @ValueInterface ${bound.name}")
        }
        if (klass.marked("MustAuto") && !klass.isValueRecord()) source.fail(klass, "@MustAuto requires a value class")
        if (klass.marked("CStruct") && klass.marked("MustAuto")) source.fail(klass, "@CStruct conflicts with @MustAuto")
        if (klass.limits(source) != StorageBounds() && !klass.isValueRecord()) source.fail(klass, "size constraints require a value class")
        declare(klass, source)
        for (prop in klass.declarations.filterIsInstance<IrProperty>()) {
            if (prop.isFakeOverride) continue
            if (prop.marked("Inline")) inlineDepth(klass, prop, source)
        }
    }

    fun inlineDepth(owner: IrClass, prop: IrProperty, source: SourceInput): Int? {
        val depth = prop.number("Inline", source, Int.MAX_VALUE) ?: return null
        if (depth < 1) source.fail(prop, "@Inline depth must be positive")
        if (owner.marked("CStruct")) source.fail(prop, "@Inline field in C layout: ${owner.name}.${prop.name}")
        val type = prop.backingField?.type ?: source.fail(prop, "@Inline requires a stored property")
        val formal = type.classifierOrNull?.owner
        if (formal is IrTypeParameter && formal.marked("Erased")) source.fail(prop, "@Inline conflicts with @Erased on ${formal.name}")
        val eligible = when (formal) {
            is IrClass -> formal.isValueRecord()
            is IrTypeParameter -> upperBounds(formal).any { it.isValueInterface() || it.isValueRecord() }
            else -> false
        }
        if (!eligible || type.isNullable()) source.fail(prop,
            "@Inline requires a non-null concrete value class or a parameter bounded by @ValueInterface: ${owner.name}.${prop.name}")
        return depth
    }

    fun use(decl: IrDeclarationWithName, arguments: List<KType>, at: SourceSpan,
            raw: List<IrType?>, context: Map<IrTypeParameter,KType>): GenericUse? {
        val generic = declarations[decl] ?: return null
        val bindings = raw.mapIndexedNotNull { i, type ->
            val param = type?.classifierOrNull?.owner as? IrTypeParameter ?: return@mapIndexedNotNull null
            if (arguments[i] != ANY || context[param] != ANY) return@mapIndexedNotNull null
            val owner = param.parent as? IrDeclarationWithName ?: return@mapIndexedNotNull null
            if (owner !in declarations) return@mapIndexedNotNull null
            if (generic.parameters[i].policy == RepresentationPolicy.SPECIALIZED) {
                throw CompilationError(Diagnostic(Stage.IR, "cannot force @Specialized from an erased argument", at))
            }
            i to param
        }
        if (bindings.isEmpty()) return observe(decl, generic, arguments, at)
        val owner = bindings.first().second.parent as IrDeclarationWithName
        if (bindings.any { it.second.parent !== owner }) {
            throw CompilationError(Diagnostic(Stage.IR, "cannot resolve erased bounds from multiple generic owners", at))
        }
        val formals = (owner as IrTypeParametersContainer).typeParameters
        val use = GenericUse(generic, arguments, at)
        val binding = bindings.associate { (i, p) ->
            i to Binding(formals.indexOf(p), (raw[i] as? IrSimpleType)?.nullability == SimpleTypeNullability.MARKED_NULLABLE)
        }
        edges.getOrPut(declarations.getValue(owner)) { mutableListOf() }.add(
            Forward(decl, use, binding, formals.map { context[it] }))
        return use
    }

    fun permitsLowerBound(decl: IrDeclarationWithName, index: Int, name: String): Boolean {
        val spec = declarations[decl]?.parameters?.getOrNull(index) ?: return true
        val lower = lowerTypes[spec] ?: return true
        return lower.fullName() == "kotlin.Nothing" || lower.lineage().any { it.fullName() == name }
    }

    private fun observe(decl: IrDeclarationWithName, generic: GenericDeclaration, arguments: List<KType>, at: SourceSpan): GenericUse {
        return uses.getOrPut(generic to arguments) {
            val parameters = (decl as IrTypeParametersContainer).typeParameters
            generic.parameters.forEachIndexed { i, spec ->
                val type = arguments[i]
                val param = parameters[i]
                fun fail(why: String): Nothing = throw CompilationError(Diagnostic(Stage.IR,
                    "${generic.name}.${spec.name} cannot use ${type.describeType()}: $why", at, related = listOf(spec.source)))
                if (param.marked("ValueOnly") && !(type is RecordType && !type.identity || type is Scalar)) fail("@ValueOnly")
                if (param.marked("IdentityOnly") && !(type is RecordType && type.identity)) fail("@IdentityOnly")
                if (spec.policy == RepresentationPolicy.ERASED && type is RefType) fail("@Erased cannot erase Ref")
                lowerTypes[spec]?.let { lower ->
                    if (type != ANY && lower.fullName() != "kotlin.Nothing") {
                        val target = when (val base = (type as? OptionalType)?.payload ?: type) {
                            is Scalar -> "kotlin." + (if (base == Scalar.BOOL) "Boolean" else base.name.lowercase().replaceFirstChar { it.uppercase() }
                                .replace("Uint","UInt").replace("Ulong","ULong").replace("Ushort","UShort").replace("Ubyte","UByte"))
                            is RecordType -> base.qualifiedName.substringBefore('<')
                            TextType -> "kotlin.String"
                            else -> base.name
                        }
                        if (!permitsLowerBound(decl, i, target)) fail("@LowerBound(${lower.fullName()})")
                    }
                }
            }
            GenericUse(generic, arguments, at)
        }
    }
}
