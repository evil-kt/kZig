@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package org.kzig.frontend.stdlib

import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.kzig.core.*
import org.kzig.frontend.coreZigHeaders

/** K2/JVM and KLIB use separate symbol tables. Match only resolved external
 * top-level functions; local, member and user-defined overloads keep their symbol. */
private fun typeKey(type: IrType): String {
    val simple = type as? IrSimpleType ?: return "?"
    val id = when (val klass = simple.classifier.owner) {
        is IrTypeParameter -> "#${klass.index}"
        is IrClass -> klass.fqNameWhenAvailable?.asString() ?: return "?"
        else -> return "?"
    }
    val args = if (simple.arguments.isEmpty()) "" else simple.arguments.joinToString(",", "<", ">") {
        val projection = it as? IrTypeProjection ?: return@joinToString "*"
        val variance = projection.variance.label
        (if (variance.isEmpty()) "" else "$variance ") + typeKey(projection.type)
    }
    return id + args + when (simple.nullability) {
        SimpleTypeNullability.MARKED_NULLABLE -> "?"
        SimpleTypeNullability.DEFINITELY_NOT_NULL -> if (simple.classifier.owner is IrTypeParameter) "&Any" else ""
        else -> ""
    }
}

private fun IrSimpleFunction.logicalName() = fqNameWhenAvailable?.asString()?.removePrefix(CORE_PREFIX)

private fun IrSimpleFunction.key(): String = buildString {
    if (isSuspend) append("suspend ")
    append(logicalName())
    if (typeParameters.isNotEmpty()) append(typeParameters.joinToString(",", "<", ">") {
        (if (it.isReified) "reified " else "") + "#" + it.index
    })
    append(parameters.joinToString(",", "(", ")") {
        val kind = when (it.kind) {
            IrParameterKind.ExtensionReceiver -> "this:"
            IrParameterKind.Regular -> ""
            else -> it.kind.toString()+":"
        }
        kind + (if (it.varargElementType != null) "vararg " else "") + typeKey(it.type)
    })
    append(":").append(typeKey(returnType))
}

internal class CoreLinker(
    private val files: List<IrFile>,
    private val inputs: Map<String,SourceInput>,
) {
    private val functions = linkedSetOf<IrSimpleFunction>()
    private val intrinsicClasses = linkedMapOf<String, SdkBinding>()
    private val exported = linkedMapOf<String, IrSimpleFunction>()
    private val names = hashSetOf<String>()
    private val internal = linkedMapOf<String, IrSimpleFunction>()

    // Do not accept arbitrary top-level initialization. The pinned Unicode
    // tables use only intArrayOf with constant elements in private vals.
    private fun IrProperty.isLookupTable(): Boolean {
        if (isVar || visibility != DescriptorVisibilities.PRIVATE || getter?.origin != IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR) return false
        val call = backingField?.initializer?.expression as? IrCall ?: return false
        if (call.symbol.owner.logicalName() != "kotlin.intArrayOf") return false
        val data = call.arguments.singleOrNull() as? IrVararg ?: return false
        return data.elements.all { (it as? IrConst)?.value is Int }
    }

    // Only a class whose complete constructor contract is supplied by the
    // runtime can be mapped. Check its bodies too: no initializer or extra
    // source logic may be discarded by the mapping.
    private fun intrinsicClass(klass: IrClass) {
        val fq = klass.fqNameWhenAvailable?.asString()?.removePrefix(CORE_PREFIX)
        if (fq != "kotlin.OutOfMemoryError" || klass.visibility != DescriptorVisibilities.PUBLIC ||
            klass.isExpect || klass.typeParameters.isNotEmpty() || klass.superTypes.map(::typeKey) != listOf("kotlin.Error")
        ) invalidSdk("unsupported Core class $fq")
        val constructors = klass.declarations.filterIsInstance<IrConstructor>()
        if (constructors.map { c -> c.parameters.map { typeKey(it.type) } }.toSet() !=
            setOf(emptyList<String>(), listOf("kotlin.String?"))) invalidSdk("invalid constructors in $fq")
        for (declaration in klass.declarations) {
            if (declaration is IrSimpleFunction && declaration.isFakeOverride ||
                declaration is IrProperty && declaration.isFakeOverride) continue
            val constructor = declaration as? IrConstructor ?: invalidSdk("unexpected Core member ${declaration.render()}")
            val body = constructor.body as? IrBlockBody ?: invalidSdk("missing constructor in $fq")
            val call = body.statements.firstOrNull() as? IrDelegatingConstructorCall
                ?: invalidSdk("expected a direct super constructor in $fq")
            if (constructor.visibility != DescriptorVisibilities.PUBLIC ||
                call.symbol.owner.parentAsClass.fqNameWhenAvailable?.asString() != "kotlin.Error" ||
                call.arguments.filterNotNull().map { (it as? IrGetValue)?.symbol } != constructor.parameters.map { it.symbol } ||
                body.statements.drop(1).any { it !is IrInstanceInitializerCall }
            ) invalidSdk("unsupported constructor body in $fq")
        }
        val source = inputs.getValue(klass.file.fileEntry.name)
        val entry = SdkBinding("class $fq", "compiler-class", source.span(klass.startOffset))
        if (intrinsicClasses.put(fq, entry) != null) invalidSdk("duplicate Core type $fq")
    }

    fun validate(): Int {
        if (files.map { it.fileEntry.name }.toSet() != inputs.keys) invalidSdk("Core KLIB source inventory mismatch")
        for (file in files) {
            val pkg = file.packageFqName.asString()
            val header = coreZigHeaders[inputs.getValue(file.fileEntry.name)]
            if (header != null) {
                if (pkg != CORE_PREFIX + header.pkg) invalidSdk("unexpected Zig package in Core KLIB: $pkg")
            } else if (pkg != CORE_PREFIX + "kotlin" && !pkg.startsWith(CORE_PREFIX + "kotlin.")) {
                invalidSdk("unexpected package in Core KLIB: $pkg")
            }
            val entries = file.declarations.mapNotNull { declaration ->
                when (declaration) {
                    is IrClass -> { intrinsicClass(declaration); null }
                    is IrSimpleFunction -> declaration
                    is IrProperty if declaration.isConst -> null
                    is IrProperty if declaration.isLookupTable() -> declaration.getter
                        ?: invalidSdk("Core table without getter: ${declaration.name}")
                    is IrProperty if !declaration.isVar && declaration.backingField == null -> declaration.getter
                        ?: invalidSdk("Core property without getter: ${declaration.name}")
                    else -> invalidSdk("unsupported Core declaration in ${file.fileEntry.name}: ${declaration.render()}")
                }
            }
            if (header != null && (entries.any { !it.isExternal } || entries.map { it.key() }.toSet() != header.targets.keys))
                invalidSdk("Zig signatures changed in Core KLIB: $pkg")
            file.declarations.clear()
            file.declarations.addAll(entries)
            for (fn in entries) {
                if (fn.isExpect || (!fn.isExternal && fn.body == null)) invalidSdk("unbound Core declaration ${fn.key()}")
                if (fn.isExternal) {
                    val known = header != null && fn.key() in header.targets
                    if (!known || fn.visibility != DescriptorVisibilities.INTERNAL) {
                        invalidSdk("invalid Core primitive signature ${fn.key()}")
                    }
                }
                functions += fn
                if (fn.visibility == DescriptorVisibilities.PUBLIC) {
                    if (exported.put(fn.key(),fn)!=null) invalidSdk("duplicate Core signature ${fn.key()}")
                    names += requireNotNull(fn.logicalName())
                } else if (fn.visibility == DescriptorVisibilities.INTERNAL && !fn.isExternal) {
                    if (internal.put(fn.key(),fn)!=null) invalidSdk("duplicate internal Core signature ${fn.key()}")
                    names += requireNotNull(fn.logicalName())
                }
            }
        }
        return functions.count { !it.isExternal }
    }

    // Kotlin exposes unsigned arithmetic as members of inline classes,
    // implemented by internal functions over either the value or its bits.
    // Match the full argument and result shapes before redirecting the call.
    private fun unsignedMember(fn: IrSimpleFunction): IrSimpleFunction? {
        val name = fn.fqNameWhenAvailable?.asString() ?: return null
        val owner = name.substringBeforeLast('.')
        val bits = when (owner) {
            "kotlin.UInt" -> "kotlin.Int"
            "kotlin.ULong" -> "kotlin.Long"
            else -> return null
        }
        val operation = name.substringAfterLast('.')
        val suffix = when (operation) {
            "div" -> "Divide"
            "rem" -> "Remainder"
            "compareTo" -> "Compare"
            "toULong", "toLong" -> if (owner == "kotlin.UInt") operation.replaceFirstChar(Char::uppercaseChar) else return null
            "toString", "toFloat", "toDouble" -> operation.replaceFirstChar(Char::uppercaseChar)
            else -> return null
        }
        if (fn.parameters.firstOrNull()?.kind != IrParameterKind.DispatchReceiver ||
            fn.parameters.any { typeKey(it.type) != owner }) return null
        val carrier = if (operation == "div" || operation == "rem") owner else bits
        val symbol = owner.lowercase() + suffix
        val parameters = fn.parameters.joinToString(",") { carrier }
        return internal["$symbol($parameters):${typeKey(fn.returnType)}"]
    }

    fun headers(extra: Set<String>): List<SourceInput> {
        validate()
        return extra.sorted().mapIndexed { i, key ->
            (exported[key] ?: invalidSdk("unknown public Core declaration $key")).publicHeader(i)
        }
    }

    private fun binding(function: IrSimpleFunction): SdkBinding {
        val source = inputs.getValue(function.file.fileEntry.name)
        val property = function.correspondingPropertySymbol?.owner
        val offset = (property?.startOffset ?: function.startOffset).coerceIn(0, source.text.length)
        val upstream = source.path.startsWith("actual/native/") || source.path.startsWith("actual/shared/")
        val origin = when {
            function.isExternal -> "primitive"
            property?.backingField != null -> "static-table"
            !source.path.startsWith("actual/") -> "common"
            else -> {
                // K2 has already actualized the IR. Retain the source modifier
                // for diagnostics, including internal actual declarations.
                val line = source.text.lastIndexOf('\n', (offset - 1).coerceAtLeast(0)) + 1
                val prefix = source.text.substring(line, offset)
                val kind = if (Regex("""\bactual\b""").containsMatchIn(prefix) ||
                    function.visibility == DescriptorVisibilities.PUBLIC) "actual" else "helper"
                (if (upstream) "upstream-" else "kzig-") + kind
            }
        }
        return SdkBinding(function.key(), origin, source.span(offset))
    }

    /** Inventory of the serialized, actualized functions. Keep file identity
     * for private overloads (for example the Unicode tables named rangeStart). */
    fun catalog(): String = buildString {
        appendLine("path\tline\tcolumn\tvisibility\torigin\tsignature")
        val entries = functions.map { binding(it) to it.visibility.name } + intrinsicClasses.values.map { it to "public" }
        val rows = entries.map { (item, visibility) ->
            val at = item.location
            val keys = listOf(at.path, at.start.line.toString(), at.start.column.toString(),
                visibility, item.origin, item.signature)
            if (keys.any { field -> field.any { it.isISOControl() } }) invalidSdk("invalid SDK catalog field")
            keys.joinToString("\t")
        }
        rows.sorted().forEach { appendLine(it) }
    }

    fun link(user: List<IrFile>, count: Int, expectedCatalog: String): LinkedCore {
        if (validate() != count || catalog() != expectedCatalog) invalidSdk("Core function inventory mismatch")
        val live = linkedSetOf<IrSimpleFunction>()
        val bridges = mutableSetOf<IrCall>()
        val classes = mutableSetOf<SdkBinding>()
        val application = user.toSet()
        val queue = ArrayDeque<IrSimpleFunction>()
        val visitor = object : IrVisitorVoid() {
            var withinSdk = false
            override fun visitElement(element: IrElement) {
                if (element is IrConstructorCall) {
                    val fq = element.symbol.owner.parentAsClass.fqNameWhenAvailable?.asString()
                        ?.removePrefix(CORE_PREFIX)?.replaceFirst("java.lang.", "kotlin.")
                    intrinsicClasses[fq]?.let { classes += it }
                }
                if (element is IrCall) {
                    val fn = element.symbol.owner
                    val implementation = when {
                        fn in functions -> fn
                        fn.parent is IrClass -> unsignedMember(fn)?.also { bridges.add(element) }
                        // K2/JVM uses an external package fragment. KLIB may
                        // materialize a dependency as an ordinary IR file.
                        fn.parent !is IrPackageFragment || fn.parent in application -> null
                        fn.fqNameWhenAvailable?.asString() !in names -> null
                        // The bootstrap Web KLIB omits reified on array intrinsics.
                        // Normalize only the exact foreign signatures seen in this KLIB.
                        fn.parent is IrFile && fn.key() == "kotlin.arrayOf<#0>(vararg kotlin.Array<out #0>):kotlin.Array<#0>" ->
                            exported["kotlin.arrayOf<reified #0>(vararg kotlin.Array<out #0>):kotlin.Array<#0>"]
                        fn.parent is IrFile && fn.key() == "kotlin.emptyArray<#0>():kotlin.Array<#0>" ->
                            exported["kotlin.emptyArray<reified #0>():kotlin.Array<#0>"]
                        // IntProgression has a counter lowering and no list storage.
                        element.arguments.firstOrNull()?.type?.classOrNull?.owner?.fqNameWhenAvailable
                            ?.asString()?.startsWith("kotlin.ranges.") == true &&
                            fn.parameters.firstOrNull()?.type?.classOrNull?.owner?.fqNameWhenAvailable
                                ?.asString() == "kotlin.collections.Iterable" -> null
                        else -> exported[fn.key()] ?: if (withinSdk) internal[fn.key()] else null
                    }
                    if (implementation != null) {
                        if (implementation !== fn) element.symbol = implementation.symbol
                        if (live.add(implementation)) queue.addLast(implementation)
                    }
                }
                element.acceptChildrenVoid(this)
            }
        }
        user.forEach { it.acceptChildrenVoid(visitor) }
        // The bootstrap KLIB also provides internal declarations. Rebind
        // those only for dependencies of the selected SDK implementation.
        visitor.withinSdk = true
        while (queue.isNotEmpty()) queue.removeFirst().acceptChildrenVoid(visitor)
        // Each read creates fresh SDK IR. Nothing survives the enclosing compilation.
        for (file in files) file.declarations.removeAll { it !in live }
        val used = files.filter { it.declarations.isNotEmpty() }
        val bindings = (live.map(::binding) + classes).sortedWith(compareBy({ it.signature }, { it.location.path }))
        val paths = bindings.mapTo(hashSetOf()) { it.location.path }
        return LinkedCore(used, inputs.filterKeys { it in paths }, bindings, bridges)
    }
}

data class LinkedCore(
    val files: List<IrFile>, val sources: Map<String, SourceInput>, val bindings: List<SdkBinding>,
    val bridges: Set<IrCall>,
)

/** Complete the IR handoff within the KLIB loader's lifetime. */
fun <T:Any> CoreLibrary.withLinkedCore(files: List<IrFile>, action: (LinkedCore) -> T): T =
    withIr { sdk -> action(CoreLinker(sdk,inputs).link(files,functions,catalog)) }
