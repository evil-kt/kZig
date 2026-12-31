@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.DependencyFlag as Flag
import org.kzig.ir.DependencyOp.*
import java.util.IdentityHashMap

/** Walk each declaration once while formal symbols are distinct. Grouping uses
 * the recipe and symbolic sites. Detailed diagnostics additionally bind sites
 * to the physical operations selected by lowering. */
internal class DependencyCollector(
    private val types: Types, private val profile: DependencyProfile?,
    private val analyzeRegions: Boolean, private val regionProfile: DependencyProfile?,
    private val extract: Boolean = false,
) {
    private val ids = linkedMapOf<IrSimpleFunction, Int>()
    private val bindings = mutableMapOf<String, DependencyInputs>()
    private val scanners = mutableListOf<Scan>()
    private var regions: RegionPlan? = null
    fun recipe(fn: IrSimpleFunction) = scanners[ids.getValue(fn)].recipe
    fun template(fn: IrSimpleFunction) = scanners[ids.getValue(fn)].template
    private val model = RegionCostModel()
    private val expandingInitializers = mutableMapOf<IrClass, Boolean>()

    /** Closed, non-transport signatures can wait for the final partition. No
     * region, liveness set or slice must exist when this question is asked. */
    fun mayDefer(fn: IrSimpleFunction): Boolean {
        val scan = scanners[ids.getValue(fn)]
        return scan.maxOperations >= model.minimumOperations && !scan.pinned &&
            scan.initializers.orEmpty().none { expandingInitializers.getOrPut(it) { it.initializerMayExpand() } }
    }

    fun collect() {
        val declarations = types.rules.functions()
        declarations.keys.forEach { ids[it as IrSimpleFunction] = ids.size }
        for ((fn, id) in ids) {
            val scan = Scan(fn, types.sourceOf(fn) ?: error("missing template source"))
            scanners += scan
            scan.read(id, declarations.getValue(fn))
        }
    }

    fun bind(fn: IrSimpleFunction, symbol: String): DependencyBinding? {
        val scan = scanners[ids[fn] ?: return null]
        if (scan.sites.isEmpty() && scan.edges.isEmpty()) return null
        val inputs = DependencyInputs()
        bindings[symbol] = inputs
        return DependencyBinding(inputs, scan.sites, scan.edges)
    }

    /** Called only after the whole-function partition has converged. Preserve
     * original template IDs even when most of the declarations are skipped. */
    fun collectRegions(full: Boolean, implementations: () -> Map<IrSimpleFunction, List<String>>): Map<String, List<ScalarSlice>> {
        fun collect(): Map<String, List<ScalarSlice>> {
            val bodies = if (extract) implementations() else emptyMap()
            val templates = mutableListOf<RegionTemplate>()
            val skipped = mutableListOf<SkippedTemplate>()
            val result = mutableMapOf<String, List<ScalarSlice>>()
            for (scan in scanners) {
                val copies = bodies[scan.fn].orEmpty()
                val reason = when {
                    full -> null
                    copies.isEmpty() -> RegionSkip.UNAVAILABLE
                    copies.size == 1 -> RegionSkip.SINGLE_BODY
                    scan.pinned -> RegionSkip.PINNED
                    scan.maxOperations < model.minimumOperations -> RegionSkip.TOO_SMALL
                    !model.couldPay(scan.maxOperations, copies.size) -> RegionSkip.COST
                    else -> null
                }
                if (reason != null) {
                    skipped += SkippedTemplate(scan.template.id, reason, scan.maxOperations)
                    continue
                }
                val outlines = if (extract && copies.size > 1) mutableListOf<ScalarSlice>() else null
                templates += RegionCollector(scan.fn, scan.source, scan.template, scan.anchors(), scan.edges, outlines).collect()
                if (outlines != null) {
                    val selected = outlines.filter { model.profitable(it.region, copies.size) && it.safe(scan.fn) }
                    if (selected.isNotEmpty()) for (symbol in copies) result[symbol] = selected
                }
            }
            regions = RegionPlan(templates, regionProfile, RegionSelection(!full, scanners.size, templates.size, skipped))
            return result
        }
        return regionProfile?.measure(::collect) ?: collect()
    }

    fun plan() = if (scanners.isEmpty()) null else DependencyPlan(scanners.map { it.template }, bindings, profile, regions)

    private inner class Scan(val fn: IrSimpleFunction, val source: SourceInput) : IrVisitorVoid() {
        val recipe = FunctionRecipe(fn)
        val sites = IdentityHashMap<IrElement, Int>(4)
        val edges = IdentityHashMap<IrCall, Int>(2)
        // Reuse the existing sparse site map. Only argument conversions and
        // collisions need additional entries before we know whether to analyze.
        private var extra: MutableMap<Int, IrElement>? = null
        var maxOperations = 0L
        var initializers: MutableSet<IrClass>? = null
        val pinned get() = template.declaration.parameters.any { it.policy == RepresentationPolicy.SPECIALIZED }
        fun anchors(): List<IrElement> {
            val nodes = MutableList<IrElement>(uses.size) { fn }
            sites.forEach { (node, i) -> nodes[i] = node }
            extra?.forEach { (i, node) -> nodes[i] = node }
            return nodes
        }
        private val uses = mutableListOf<DependencySite>()
        private val calls = mutableListOf<DependencyCall>()
        private val parameters = fn.typeParameters.mapIndexed { i, p -> p.symbol to i }.toMap()
        lateinit var template: DependencyTemplate

        fun read(id: Int, declaration: GenericDeclaration) {
            fn.parameters.forEachIndexed { i, p -> add(p, p.type, PARAMETER, Flag.REPRESENTATION, slot = i) }
            add(fn, fn.returnType, RESULT, Flag.REPRESENTATION)
            fn.parameters.forEach { it.defaultValue?.accept(this, null) }
            fn.body?.accept(this, null)
            template = DependencyTemplate(id, declaration, uses, calls, fn.expandsAtCallSite())
        }

        private fun depends(type: IrType?): Boolean {
            val t = type as? IrSimpleType ?: return false
            return (t.classifier.owner as? IrTypeParameter)?.symbol in parameters ||
                t.arguments.any { depends(it.typeOrNull) }
        }

        private fun subject(type: IrType?): DependencySubject {
            val indices = linkedSetOf<Int>()
            fun render(raw: IrType?): String {
                val t = raw as? IrSimpleType ?: return "*"
                val owner = t.classifier.owner
                val name = when (owner) {
                    is IrTypeParameter -> {
                        parameters[owner.symbol]?.let(indices::add)
                        owner.name.asString()
                    }
                    is IrClass -> owner.fqNameWhenAvailable?.asString() ?: owner.name.asString()
                    else -> "*"
                }
                val args = if (t.arguments.isEmpty()) "" else t.arguments.joinToString(",", "<", ">") { render(it.typeOrNull) }
                return name + args + if (t.nullability == SimpleTypeNullability.MARKED_NULLABLE) "?" else ""
            }
            val text = render(type)
            val direct = ((type as? IrSimpleType)?.classifier?.owner as? IrTypeParameter)?.let { parameters[it.symbol] }
            return DependencySubject(text, indices.toList(), direct)
        }

        private fun add(node: IrElement, type: IrType?, op: DependencyOp, flags: Int,
                        member: String? = null, slot: Int? = null) {
            if (!depends(type)) return
            if (op != PARAMETER && op != RESULT) {
                val unbound = if (slot == null) sites.put(node, uses.size) else uses.size
                if (analyzeRegions && unbound != null) {
                    val rest = extra ?: mutableMapOf<Int, IrElement>().also { extra = it }
                    rest[unbound] = node
                }
            }
            uses += DependencySite(op, subject(type), flags, source.at(node), member, slot)
        }

        private fun erased(type: IrType): Boolean {
            val owner = type.classOrNull?.owner ?: return false
            return owner.fqNameWhenAvailable?.asString() == "kotlin.Any" || types.interfaceOf(owner) != null
        }

        private fun conversion(node: IrElement, value: IrExpression?, target: IrType) {
            if (value != null && depends(value.type) && erased(target)) {
                add(node, value.type, BOX, Flag.IDENTITY or Flag.MEMORY)
            }
        }

        override fun visitElement(element: IrElement) {
            recipe.visit(element)
            if (analyzeRegions) {
                maxOperations += scalarWeight(element)
                if (extract && element is IrConstructorCall) {
                    val owner = types.initialized[types.declarations[element.type.classOrNull?.owner]]
                    if (owner != null) {
                        val set = initializers ?: mutableSetOf<IrClass>().also { initializers = it }
                        set += owner
                    }
                }
            }
            when (element) {
                is IrCall -> inspect(element)
                is IrReturn -> if (element.returnTargetSymbol == fn.symbol) conversion(element, element.value, fn.returnType)
                is IrVariable -> conversion(element, element.initializer, element.type)
                is IrSetValue -> conversion(element, element.value, element.symbol.owner.type)
                // The join may already be typed as Any. The concrete value is
                // converted at each incoming arm, before the outer return.
                is IrWhen -> element.branches.forEach { conversion(it, it.result, element.type) }
                is IrTry -> {
                    conversion(element, element.tryResult, element.type)
                    element.catches.forEach { conversion(it, it.result, element.type) }
                }
                is IrTypeOperatorCall -> {
                    if (element.operator != IrTypeOperator.IMPLICIT_COERCION_TO_UNIT) {
                        if (depends(element.typeOperand)) add(element, element.typeOperand, TYPE_TEST, Flag.IDENTITY)
                        else if (depends(element.argument.type)) {
                            if (erased(element.typeOperand)) conversion(element, element.argument, element.typeOperand)
                            else add(element, element.argument.type, TYPE_TEST, Flag.IDENTITY)
                        }
                    }
                }
                is IrConstructorCall -> if (depends(element.type)) {
                    val array = element.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() == "kotlin.Array"
                    add(element, element.type, STORAGE, storageMask or if (array) Flag.STRIDE else 0, "construct")
                }
                is IrStringConcatenation -> element.arguments.forEachIndexed { i, arg ->
                    add(element, arg.type, METHOD, Flag.METHOD, "toString", i)
                }
            }
            element.acceptChildrenVoid(this)
        }

        private fun inspect(call: IrCall) {
            val target = call.symbol.owner
            val receiver = call.arguments.firstOrNull()?.type
            val callee = ids[target]
            recipe.inspectCall(call, callee != null)
            // Keep calls to a user template even for fixed substitutions. Avoid
            // formatting fully qualified names for unrelated scalar operations.
            if (callee == null && !depends(call.type) && call.arguments.none { depends(it?.type) } &&
                call.typeArguments.none(::depends)) return
            val name = target.name.asString()
            val fq = target.fqNameWhenAvailable?.asString()
            // K2's equality intrinsics have Any? formals. They lower directly to
            // typed comparisons, not to a pair of ordinary erased parameters.
            if (fq == "kotlin.internal.ir.EQEQ" || fq == "kotlin.internal.ir.EQEQEQ") {
                val operand = call.arguments.firstOrNull { depends(it?.type) }
                add(call, operand?.type, METHOD, Flag.REPRESENTATION or Flag.METHOD, name)
                return
            }
            if (callee != null) {
                edges[call] = calls.size
                calls += DependencyCall(callee, call.typeArguments.map(::subject), source.at(call))
            }
            call.arguments.forEachIndexed { i, arg ->
                if (arg == null || !depends(arg.type)) return@forEachIndexed
                val expected = target.parameters.getOrNull(i)?.type ?: return@forEachIndexed
                val param = expected.classifierOrNull?.owner as? IrTypeParameter
                if (param?.marked("Erased") == true ||
                    (target.parameters[i].kind == IrParameterKind.Regular && erased(expected))) {
                    add(call, arg.type, BOX, Flag.IDENTITY or Flag.MEMORY, "argument", i)
                }
            }
            if (callee != null) return
            val property = target.correspondingPropertySymbol?.owner
            val container = receiver?.classOrNull?.owner?.fqNameWhenAvailable?.asString()
            when {
                fq in sequenceFactories -> add(call, call.type, STORAGE, storageMask or Flag.STRIDE, name)
                fq == "kzig.elementStride" -> add(call, receiver, ACCESS, Flag.STRIDE, name)
                container == "kotlin.Array" || container?.startsWith("kotlin.collections.") == true -> {
                    if (name != "<get-size>") {
                        val write = name in setOf("set", "add", "copyOf", "asReversed")
                        add(call, receiver, ACCESS, Flag.STRIDE or Flag.MEMORY or if (write) Flag.GC_SCAN else 0, name)
                    }
                }
                RefKind.entries.any { it.fq == container } ->
                    add(call, receiver, ACCESS, Flag.MEMORY, name)
                property != null && property.backingField != null -> add(call, receiver, FIELD,
                    Flag.FIELD_OFFSET or if (target == property.setter) Flag.MEMORY else 0, property.name.asString())
                target.parent is IrClass && depends(receiver) ->
                    add(call, receiver, METHOD, Flag.METHOD, name)
                else -> {
                    // Keep unsupported intrinsics opaque. In particular this is
                    // not permission to pool an unmodelled operation.
                    for (type in call.typeArguments) add(call, type, OTHER, Flag.UNKNOWN, name)
                    if (call.typeArguments.isEmpty() && target.parent !is IrFile) {
                        call.arguments.forEachIndexed { i, arg ->
                            add(call, arg?.type, OTHER, Flag.UNKNOWN, name, i)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val storageMask = Flag.SIZE or Flag.ALIGNMENT or Flag.GC_SCAN or Flag.MEMORY
    }
}

internal class DependencyBinding(
    private val inputs: DependencyInputs,
    private val sites: Map<IrElement, Int>,
    private val edges: Map<IrCall, Int>,
) {
    fun observe(node: IrElement, lowered: Expression) {
        sites[node]?.let { inputs.operations[it] = lowered }
    }

    fun called(node: IrCall, symbol: String) {
        edges[node]?.let { inputs.targets[it] = symbol }
    }
}
