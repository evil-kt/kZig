@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import java.util.IdentityHashMap
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.kzig.core.SourceInput
import org.kzig.core.SourceSpan
import org.kzig.ir.*
import org.kzig.ir.SpecializationRegionKind as Kind

/** Every operation that can occur in an eligible scalar fragment is counted
 * here. Calls that turn out to be typed or effectful only loosen this bound. */
internal fun scalarWeight(element: IrElement): Int = when (element) {
    is IrCall -> 1
    is IrLoop -> 2
    is IrWhen -> (element.branches.size - 1).coerceAtLeast(1)
    else -> 0
}

/**
 * One structured control-flow summary per K2 template. Straight-line expressions
 * split in evaluation order. Keep a loop or branch together, including its guard.
 * Nothing in this pass rewrites K2, constructs a physical body or moves code.
 */
internal class RegionCollector(
    private val fn: IrSimpleFunction,
    private val source: SourceInput,
    private val template: DependencyTemplate,
    anchors: List<IrElement>,
    private val calls: Map<IrCall, Int>,
    private val outlines: MutableList<ScalarSlice>? = null,
) {
    private val sites = IdentityHashMap<IrElement, MutableList<Int>>()
    private val formals = fn.typeParameters.mapIndexed { index, p -> p.symbol to index }.toMap()
    private val variables = mutableMapOf<IrValueSymbol, RegionValue>()
    private val fragments = mutableListOf<Fragment>()
    private var nextId = 0
    private val result = value("result", fn.returnType)
    private val temporaries = outlines?.let { mutableMapOf<Int, IrCall>() }
    private var statementIndex = 0

    init {
        anchors.forEachIndexed { i, node ->
            if (node !== fn && node !is IrValueParameter) sites.getOrPut(node) { mutableListOf() }.add(i)
        }
    }

    private fun value(name: String, type: IrType): RegionValue {
        val t = type as? IrSimpleType
        val classifier = t?.classifier?.owner
        val label = when (classifier) {
            is IrClass -> classifier.fqNameWhenAvailable?.asString() ?: classifier.name.asString()
            is IrTypeParameter -> classifier.name.asString()
            else -> "*"
        }
        return RegionValue(nextId++, name, label, type.isPrimitiveType() && !type.isNullable())
    }

    private fun slot(symbol: IrValueSymbol) = variables.getOrPut(symbol) {
        value(symbol.owner.name.asString(), symbol.owner.type)
    }

    private inner class Fragment(node: IrElement) : IrVisitorVoid() {
        val first = statementIndex
        var last = statementIndex
        var span = source.at(node)
        var operations = 0
        var loops = 0
        var branches = 0
        val inputs = linkedSetOf<RegionValue>()
        val writes = linkedSetOf<RegionValue>()
        val declared = mutableSetOf<RegionValue>()
        val params = sortedSetOf<Int>()
        val consumers = linkedSetOf<Int>()
        val edges = linkedSetOf<Int>()
        val limits = linkedSetOf<RegionLimit>()

        fun uses(type: IrType?) {
            val t = type as? IrSimpleType ?: return
            (t.classifier.owner as? IrTypeParameter)?.let { formals[it.symbol]?.let(params::add) }
            for (arg in t.arguments) uses(arg.typeOrNull)
        }

        fun consume(element: IrElement) {
            sites[element]?.forEach { index ->
                consumers += index
                val site = template.sites[index]
                params += site.subject.parameters
                when (site.op) {
                    DependencyOp.METHOD -> limits += RegionLimit.CALL
                    DependencyOp.BOX -> {
                        // K2 may represent a conversion to Any by the expected
                        // type alone. Count the boundary even for a bare return.
                        operations++
                        limits += RegionLimit.MEMORY
                    }
                    DependencyOp.FIELD, DependencyOp.ACCESS, DependencyOp.STORAGE ->
                        limits += RegionLimit.MEMORY
                    else -> limits += RegionLimit.UNKNOWN
                }
            }
        }

        fun inspect(element: IrElement) {
            consume(element)
            operations += scalarWeight(element)
            when (element) {
                is IrCall -> {
                    val edge = calls[element]
                    if (edge != null) {
                        edges += edge
                        for (arg in template.calls[edge].arguments) params += arg.parameters
                        limits += RegionLimit.CALL
                    } else if (!scalarOperation(element)) {
                        val target = element.symbol.owner
                        val receiver = element.arguments.firstOrNull()?.type?.classOrNull?.owner?.fqNameWhenAvailable?.asString()
                        limits += when {
                            target.name.asString() in setOf("div", "rem") -> RegionLimit.THROW
                            RefKind.entries.any { it.fq == receiver } || receiver == "kotlin.Array" ||
                                receiver?.startsWith("kotlin.collections.") == true ||
                                target.correspondingPropertySymbol?.owner?.backingField != null -> RegionLimit.MEMORY
                            else -> RegionLimit.CALL
                        }
                    }
                }
                is IrLoop -> loops++
                is IrWhen -> branches++
                is IrGetValue -> {
                    uses(element.type)
                    val v = slot(element.symbol)
                    if (v !in declared) inputs += v
                }
                is IrVariable -> {
                    uses(element.type)
                    if (!element.type.isPrimitiveType()) limits += RegionLimit.NON_SCALAR
                    declared += slot(element.symbol)
                }
                is IrSetValue -> {
                    val v = slot(element.symbol)
                    uses(element.symbol.owner.type)
                    if (!v.scalar) limits += RegionLimit.NON_SCALAR
                    if (v !in declared) {
                        // A loop can run zero times, and a branch can skip the write.
                        inputs += v
                        writes += v
                    }
                }
                is IrThrow, is IrTry -> { operations++; limits += RegionLimit.THROW }
                is IrBreakContinue, is IrReturn -> limits += RegionLimit.CONTROL
                is IrConstructorCall, is IrFieldAccessExpression, is IrVararg, is IrStringConcatenation -> {
                    operations++
                    limits += RegionLimit.MEMORY
                }
                is IrTypeOperatorCall -> if (element.operator != IrTypeOperator.IMPLICIT_COERCION_TO_UNIT) {
                    operations++
                    limits += RegionLimit.UNKNOWN
                }
                is IrBlock, is IrComposite, is IrBranch, is IrConst -> Unit
                else -> limits += RegionLimit.UNKNOWN
            }
        }

        override fun visitElement(element: IrElement) {
            inspect(element)
            if (element !is IrFunction) element.acceptChildrenVoid(this)
        }

        fun pure() = params.isEmpty() && limits.isEmpty() && consumers.isEmpty() && edges.isEmpty()

        fun append(other: Fragment) {
            last = other.last
            inputs += other.inputs.filterNot { it in writes }
            writes += other.writes
            loops += other.loops
            branches += other.branches
            operations += other.operations
            if (other.span.end.line > span.end.line ||
                other.span.end.line == span.end.line && other.span.end.column > span.end.column)
                span = span.copy(end = other.span.end)
        }

        fun region(id: Int, outputs: List<RegionValue>): SpecializationRegion {
            if (inputs.any { !it.scalar } || outputs.any { !it.scalar }) limits += RegionLimit.NON_SCALAR
            if (outputs.size > 1) limits += RegionLimit.MULTIPLE_OUTPUTS
            if (outputs.isEmpty()) limits += RegionLimit.NO_RESULT
            if (template.declaration.parameters.any { it.policy == RepresentationPolicy.SPECIALIZED })
                limits += RegionLimit.PINNED
            val kind = when {
                loops != 0 -> Kind.LOOP
                branches != 0 -> Kind.BRANCH
                params.isEmpty() && consumers.isEmpty() && edges.isEmpty() &&
                    limits.all { it == RegionLimit.PINNED || it == RegionLimit.NO_RESULT ||
                        it == RegionLimit.MULTIPLE_OUTPUTS } -> Kind.LINEAR
                else -> Kind.BARRIER
            }
            return SpecializationRegion(id, kind, span, operations, loops, branches, inputs.toList(), outputs,
                params.toList(), consumers.toList(), edges.toList(), limits.toList())
        }
    }

    private fun emit(part: Fragment) {
        val previous = fragments.lastOrNull()
        if (part.pure() && previous?.pure() == true) previous.append(part) else fragments += part
    }

    // Split e.g. (x.score() * 31) + 1 at the typed call. The scalar result
    // is a live input to the following segment, with no inherited T dependency.
    private fun expression(node: IrExpression, destination: RegionValue? = null, owner: IrElement = node): RegionValue? {
        if (node is IrGetValue && destination == null) return slot(node.symbol)
        if (node is IrConst && destination == null) return null
        val part = Fragment(owner)
        if (owner !== node) part.consume(owner)
        if (destination != null && !destination.scalar) part.limits += RegionLimit.NON_SCALAR
        if (node is IrCall) {
            for (arg in node.arguments) {
                if (arg == null) { part.limits += RegionLimit.UNKNOWN; continue }
                part.uses(arg.type)
                expression(arg)?.let(part.inputs::add)
            }
            part.inspect(node)
        } else node.accept(part, null)
        val output = destination ?: if (node.type.isUnit() || node.type.isNothing()) null else value("tmp$nextId", node.type)
        if (output != null && destination == null && node is IrCall) temporaries?.put(output.id, node)
        if (output != null) part.writes += output
        emit(part)
        return output
    }

    private fun statement(s: IrStatement) {
        when (s) {
            is IrVariable -> s.initializer?.let { expression(it, slot(s.symbol), s) }
            is IrSetValue -> expression(s.value, slot(s.symbol), s)
            is IrReturn -> if (s.returnTargetSymbol == fn.symbol) expression(s.value, result, s)
                else expression(s)
            is IrExpression -> expression(s)
            else -> emit(Fragment(s).also { it.limits += RegionLimit.UNKNOWN })
        }
    }

    fun collect(): RegionTemplate {
        val body = fn.body as? IrBlockBody ?: return RegionTemplate(template.id, emptyList())
        for ((i, s) in body.statements.withIndex()) {
            statementIndex = i
            statement(s)
        }
        // Backwards liveness on the sequence of structured fragments.
        val live = mutableSetOf(result)
        val reversed = mutableListOf<Pair<Fragment, List<RegionValue>>>()
        for (part in fragments.asReversed()) {
            val outputs = part.writes.filter { it in live }
            live.removeAll(part.writes)
            live += part.inputs
            if (part.operations != 0) reversed += part to outputs
        }
        val regions = reversed.asReversed().mapIndexed { i, (part, outputs) -> part.region(i, outputs) }
        if (outlines != null) {
            val owners = variables.entries.associate { (symbol, port) -> port.id to symbol }
            val indices = fragments.withIndex().associate { (i, part) -> part to i }
            for ((region, saved) in regions.zip(reversed.asReversed())) {
                if (region.limits.isNotEmpty() || region.inputs.size != 1 || region.outputs.size != 1 ||
                    region.parameters.isNotEmpty() || region.operations < RegionCostModel().minimumOperations) continue
                val part = saved.first
                val i = indices.getValue(part)
                val input = region.inputs.single().id
                val output = region.outputs.single().id
                val seed = temporaries?.get(input)
                // Never drop a prefix/suffix of the same statement. The sole
                // exception is a scalar seed call evaluated once by the caller.
                if (fragments.getOrNull(i + 1)?.first == part.last) continue
                if (fragments.getOrNull(i - 1)?.last == part.first && seed == null) continue
                if (owners[input] == null && seed == null || owners[output] == null && output != result.id) continue
                outlines += ScalarSlice(template.id, region, part.first, part.last, owners[input], seed, owners[output])
            }
        }
        return RegionTemplate(template.id, regions)
    }

    companion object {
        fun scalarOperation(call: IrCall): Boolean {
            if (!call.type.isPrimitiveType() || call.arguments.any { it == null || !it.type.isPrimitiveType() }) return false
            val owner = call.symbol.owner
            val name = owner.fqNameWhenAvailable?.asString() ?: return false
            return name.substringBeforeLast('.') in scalarOwners && owner.name.asString() in safeOperators
        }

        private val scalarOwners = setOf("kotlin.internal.ir", "kotlin.Int", "kotlin.Long", "kotlin.Byte", "kotlin.Short",
            "kotlin.Boolean", "kotlin.Char", "kotlin.Float", "kotlin.Double")
        private val safeOperators = setOf("plus", "minus", "times", "inc", "dec", "and", "or", "xor", "inv",
            "shl", "shr", "ushr", "unaryMinus", "unaryPlus", "not", "less", "greater", "lessOrEqual",
            "greaterOrEqual", "EQEQ", "EQEQEQ", "compareTo", "toByte", "toShort", "toInt", "toLong",
            "toFloat", "toDouble", "toChar")
    }
}
