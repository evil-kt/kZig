@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package org.kzig.lowering

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.kzig.core.*
import org.kzig.ir.*

internal fun IrSimpleFunction.customAccessor() = correspondingPropertySymbol != null &&
    origin != IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR && body != null

internal fun IrClass.explicitMethods(): List<IrSimpleFunction> = buildList {
    for (member in declarations.sortedBy { it.startOffset }) when (member) {
        is IrSimpleFunction -> if (!member.isFakeOverride && member.origin != IrDeclarationOrigin.GENERATED_DATA_CLASS_MEMBER)
            add(member)
        is IrProperty -> if (!member.isFakeOverride)
            addAll(listOfNotNull(member.getter, member.setter).filter { it.customAccessor() })
    }
}

/** Derive the public Zig surface from K2 declarations. Constructor and
 * accessor bodies enter the normal analysis graph before layout selection. */
internal class KotlinExports(
    private val files: List<IrFile>,
    private val sources: Map<String, SourceInput>,
    private val types: Types,
    private val signatures: Map<IrSimpleFunction, LogicalFunction>,
    private val globals: MutableSet<String>,
    private val bodies: MutableList<PhysicalFunction>,
    private val selections: Map<String, List<List<String>>>,
    private val calls: Map<String, List<List<String>>>,
    private val specialize: (IrSimpleFunction, List<KType>) -> LogicalFunction,
    private val lower: (IrFunction, LogicalFunction, LogicalFunction?) -> PhysicalFunction,
) {
    private fun IrDeclarationWithVisibility.visible() = visibility == DescriptorVisibilities.PUBLIC
    private fun fail(message: String, site: SourceSpan? = null): Nothing =
        throw CompilationError(Diagnostic(Stage.IR, message, site))

    private val candidates = linkedMapOf<IrClass, RecordType>()
    private val usedSelections = mutableSetOf<String>()
    private val declarations = linkedMapOf<IrFunction, Int>()
    private val constructors = mutableMapOf<Triple<IrConstructor, RecordType, Int>, LogicalFunction>()
    private val accessors = mutableMapOf<Pair<Field, Boolean>, LogicalFunction>()
    private val bridges = mutableMapOf<Triple<String, List<KType>, KType>, LogicalFunction>()

    private fun visibleType(klass: IrClass, identity: Boolean): Boolean = identity || klass.isData || klass.isValue

    private fun hidesStorage(klass: IrClass): Boolean = klass.primaryConstructor?.visible() != true ||
        klass.declarations.filterIsInstance<IrProperty>().any {
            !it.isFakeOverride && it.backingField != null && (!it.visible() || it.setter?.visible() == false ||
                it.getter?.customAccessor() == true || it.setter?.customAccessor() == true)
        }

    fun build(packages: Set<String>): Map<String, KotlinModule> {
        if (packages.isEmpty() && selections.isEmpty()) return emptyMap()
        for ((klass, record) in types.declarations) {
            if (klass.visible() && klass.file.packageFqName.asString() in packages && record.zigDeclaration == null &&
                types.sourceOf(klass)?.module == "main" && visibleType(klass, record.identity)) candidates[klass] = record
        }
        val result = packages.sorted().associateWith(::module)
        for (key in selections.keys - usedSelections)
            fail("no exported generic '$key' for --zig-specialize, check --zig-export and visibility")
        return result
    }

    private fun module(pkg: String): KotlinModule {
        if (pkg.split('.').any { !it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) }) fail("invalid Kotlin package '$pkg'")
        val declarations = files.filter {
            it.packageFqName.asString() == pkg && sources[it.fileEntry.name]?.module == "main"
        }.flatMap { file -> file.declarations.sortedBy { it.startOffset } }
            .filterIsInstance<IrDeclarationWithVisibility>().filter { it.visible() }
        val overloaded = declarations.filterIsInstance<IrSimpleFunction>()
            .groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
        val classes = mutableListOf<KotlinClass>()
        val functions = mutableListOf<KotlinEntry>()
        val constants = linkedMapOf<String, String>()
        val names = mutableSetOf<String>()
        val overloads = mutableSetOf<String>()
        for (decl in declarations) {
            val source = sources.getValue(decl.file.fileEntry.name)
            val name = (decl as? IrDeclarationWithName)?.name?.asString() ?: continue
            when (decl) {
                is IrClass -> {
                    if (decl.kind != ClassKind.CLASS || decl.typeParameters.isEmpty() && decl !in types.declarations) continue
                    val identity = types.declarations[decl]?.identity ?: !decl.isData
                    if (!visibleType(decl, identity)) continue
                    for (args in variants(decl, source)) {
                        val record = types.declarations[decl] ?: types.exportedInstance(decl, args, source)
                        if (record.zigDeclaration == null) classes += exportClass(decl, record, args, source)
                    }
                }
                is IrProperty -> {
                    val suffix = name.replaceFirstChar { it.uppercase() }
                    if (decl.isConst && types.packageFields[decl]?.type is Scalar) {
                        if (!names.add(name)) fail("ambiguous Zig export '$pkg.$name'", source.at(decl))
                        constants[name] = types.packageFields.getValue(decl).name
                    }
                    for (access in listOfNotNull(decl.getter, decl.setter)) {
                        if (!access.visible()) continue
                        val key = (if (access == decl.setter) "set" else "get") + suffix
                        if (!names.add(key)) fail("ambiguous Zig export '$pkg.$key'", source.at(access))
                        functions += entry(key, access, signatures.getValue(access))
                    }
                    continue
                }
                is IrSimpleFunction -> {
                    if (decl.parameters.any { it.kind != IrParameterKind.Regular } ||
                        decl.typeParameters.isEmpty() && signatures[decl]?.linkage != Linkage.INTERNAL ||
                        decl.expandsAtCallSite()) continue
                    for (args in variants(decl, source)) {
                        functions += functionEntries(name, decl, specialize(decl, args), args, decl.name in overloaded)
                    }
                    if (!overloads.add(name)) continue
                }
                else -> continue
            }
            if (!names.add(name)) fail("ambiguous Zig export '$pkg.$name', expose a uniquely named Kotlin declaration", source.at(decl))
        }
        if (classes.isEmpty() && functions.isEmpty()) fail("no exportable Kotlin declarations in package '$pkg'")
        return KotlinModule(functions, classes, constants)
    }

    // T with upper bound Any? still denotes the concrete non-null Zig argument.
    private fun IrType.exportedNullable() =
        (this as? IrSimpleType)?.nullability == SimpleTypeNullability.MARKED_NULLABLE

    private inline fun <T> withBindings(parameters: List<IrTypeParameter>, args: List<KType>, block: () -> T): T {
        val previous = types.typeArguments
        types.typeArguments = previous + parameters.zip(args)
        return try { block() } finally { types.typeArguments = previous }
    }

    private fun functionEntries(
        name: String, fn: IrSimpleFunction, target: LogicalFunction, args: List<KType>, overloaded: Boolean,
    ): List<KotlinEntry> {
        val required = if (overloaded) fn.parameters.indexOfLast { it.defaultValue == null } + 1 else fn.parameters.size
        return (fn.parameters.size downTo required).map { entry(name, fn, target, args, it) }
    }

    private fun entry(
        name: String, fn: IrFunction, target: LogicalFunction,
        args: List<KType> = emptyList(), arity: Int = target.parameters.size,
    ): KotlinEntry = withBindings(fn.typeParameters, args) {
        val source = sources.getValue(fn.file.fileEntry.name)
        val views = mutableMapOf<Int, List<KType>>()
        fun surface(index: Int, raw: IrType, physical: KType): KType {
            val resolved = if (physical is DynamicType) types.resolve(raw, source, fn) else physical
            val record = ((resolved as? OptionalType)?.payload ?: resolved) as? RecordType
            if (record != null && ANY in record.arguments) {
                val params = (raw as? IrSimpleType)?.arguments.orEmpty()
                val view = params.map { arg ->
                    types.resolve(arg.typeOrNull ?: source.fail(fn, "star projection in erased Zig view"), source, fn)
                }
                if (view.size != record.arguments.size || ANY in view)
                    source.fail(fn, "missing concrete type arguments for ${record.qualifiedName}")
                views[index] = view
            }
            return resolved
        }
        val params = target.parameters.take(arity).mapIndexed { i, p ->
            val concrete = surface(i, fn.parameters[i].type, p.type)
            if (concrete == p.type) p else Slot(p.name, concrete, source = p.source)
        }
        val output = surface(-1, fn.returnType, target.result)
        val signature = if (output == target.result && params == target.parameters) target else
            bridges.getOrPut(Triple(target.symbol, params.map { it.type }, output)) {
                val label = unique("kz_bridge_${target.symbol}", globals)
                val bridge = LogicalFunction(label, Linkage.INTERNAL, params, output, target.location,
                    sourceName = target.sourceName)
                bodies += lower(fn, bridge, target)
                bridge
            }
        val nullable = signature.parameters.indices.filterTo(mutableSetOf()) { i ->
            (signature.parameters[i].type as? RecordType)?.identity == true && fn.parameters[i].type.exportedNullable()
        }
        val result = fn !is IrConstructor && (signature.result as? RecordType)?.identity == true && fn.returnType.exportedNullable()
        KotlinEntry(name, signature.symbol, HandleNullability(nullable, result), args,
            declarations.getOrPut(fn) { declarations.size }, fn.parameters.size - signature.parameters.size, views)
    }

    private fun exportClass(klass: IrClass, record: RecordType, actual: List<KType>, source: SourceInput): KotlinClass {
        val members = mutableListOf<KotlinEntry>()
        record.opaqueZigExport = !record.identity && (ANY in record.arguments || hidesStorage(klass) || record.fields.any { it.type is OptionalType })
        val names = mutableSetOf<String>()
        val overloads = mutableSetOf<String>()
        if (record.identity || record.opaqueZigExport) names += listOf("retain", "persist", "release", "kzt_handle")
        else names += record.fields.map { it.name }
        fun reserve(name: String, at: SourceSpan) {
            if (!names.add(name)) fail("ambiguous Zig member '${record.qualifiedName}.$name'", at)
        }
        val previous = types.typeArguments
        try {
            types.typeArguments = klass.typeParameters.zip(actual).toMap()
            val ctorNames = mutableSetOf<String>()
            val visibleCtors = klass.constructors.filter { it.visible() }.sortedBy { it.startOffset }.toList()
            for (ctor in visibleCtors) {
                val at = source.at(ctor)
                val required = ctor.parameters.indexOfLast { it.defaultValue == null } + 1
                for (arity in ctor.parameters.size downTo required) {
                    val name = when (arity) {
                        ctor.parameters.size -> "init"
                        0 -> "initDefault"
                        else -> "initWith$arity"
                    }
                    if (ctorNames.add(name)) reserve(name, at)
                    val logical = constructors.getOrPut(Triple(ctor, record, arity)) {
                        withBindings(klass.typeParameters, record.arguments) {
                            val params = ctor.parameters.take(arity).map {
                                if (it.kind != IrParameterKind.Regular) source.fail(it, "expected a regular constructor parameter")
                                Slot(it.name.asString(), types.resolve(it.type, source, it), source = source.at(it))
                            }
                            val label = unique("kz_${record.name}_$name", globals)
                            val physical = LogicalFunction(label, Linkage.INTERNAL, params, record, at,
                                sourceName = "${record.qualifiedName}.<init>")
                            bodies += lower(ctor, physical, null)
                            physical
                        }
                    }
                    val exported = entry(name, ctor, logical)
                    members += exported
                    if (visibleCtors.size > 1 && name != "init") members += exported.copy(name = "init")
                }
            }
            for (property in klass.declarations.filterIsInstance<IrProperty>().sortedBy { it.startOffset }) {
                if (!property.visible() || property.isFakeOverride) continue
                val field = record.fields.find { it.name == property.name.asString() }
                val suffix = property.name.asString().replaceFirstChar { it.uppercase() }
                for (accessor in listOfNotNull(property.getter, property.setter)) {
                    if (!accessor.visible()) continue
                    val write = accessor == property.setter
                    val name = (if (write) "set" else "get") + suffix
                    reserve(name, source.at(accessor))
                    val logical = if (!accessor.customAccessor()) {
                        val storage = field ?: source.fail(property, "missing backing storage")
                        accessors.getOrPut(storage to write) { accessor(record, storage, name, write) }
                    } else specialize(accessor, actual)
                    members += entry(name, accessor, logical)
                }
            }
            val methods = klass.explicitMethods().filter { it.visible() && it.correspondingPropertySymbol == null }
            val overloaded = methods.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
            for (method in methods) {
                if (method.parameters.any { it.kind !in setOf(IrParameterKind.Regular, IrParameterKind.DispatchReceiver) }) continue
                val name = method.name.asString()
                if (overloads.add(name)) reserve(name, source.at(method))
                for (args in variants(method, source)) {
                    members += functionEntries(name, method, specialize(method, actual + args), args, method.name in overloaded)
                }
            }
        } finally {
            types.typeArguments = previous
        }
        return KotlinClass(klass.name.asString(), record, members, actual)
    }

    private fun accessor(record: RecordType, field: Field, name: String, write: Boolean): LogicalFunction {
        val at = field.source
        val self = Slot("self", record, true, at).also {
            it.receiver = true
            it.written = write && !record.identity
            it.read = true
        }
        val params = mutableListOf(self)
        val body = if (write) {
            val value = Slot("value", field.type, source = at).also { it.read = true }
            params += value
            listOf(SetField(field, Read(self), Read(value), at))
        } else listOf(Return(GetField(field, Read(self)), at))
        val symbol = unique("kz_${record.name}_$name", globals)
        val result = if (write) Scalar.UNIT else field.type
        val label = "${record.qualifiedName}.$name"
        bodies += PhysicalFunction(symbol, Linkage.INTERNAL, params, result, at, body, member = true, sourceName = label)
        return LogicalFunction(symbol, Linkage.INTERNAL, params, result, at, sourceName = label)
    }

    private fun variants(decl: IrTypeParametersContainer, source: SourceInput): List<List<KType>> {
        if (decl.typeParameters.isEmpty()) return listOf(emptyList())
        val key = (decl as IrDeclarationWithName).fqNameWhenAvailable!!.asString()
        val selected = selections[key]
        val domains = decl.typeParameters.mapIndexed { index, param ->
            val bounds = param.superTypes.mapNotNull { it.classFqName?.asString() }
            val limits = param.limits(source)
            val choices = linkedMapOf<String, KType>()
            for ((name, value) in scalarTypes) {
                if (!types.rules.permitsLowerBound(decl, index, "kotlin.$name") ||
                    param.marked("IdentityOnly") || param.marked("CStructOnly") ||
                    limits.violation(value.bytes, value.bytes) != null) continue
                if (bounds.all {
                    when (it) {
                        "kotlin.Any", "kotlin.Comparable" -> true
                        "kotlin.Number" -> value in numbers
                        else -> it == "kotlin.$name"
                    }
                }) choices[zigScalars.getValue(value)] = value
            }
            if ((types.usesText || selected != null || "kotlin.String" in bounds) &&
                !param.marked("IdentityOnly") && !param.marked("ValueOnly") && !param.marked("CStructOnly") &&
                limits == StorageBounds() && types.rules.permitsLowerBound(decl, index, "kotlin.String") &&
                bounds.all { it in setOf("kotlin.Any", "kotlin.CharSequence", "kotlin.String") })
                choices["kotlin.String"] = TextType
            for ((klass, type) in candidates) {
                if (!types.rules.permitsLowerBound(decl, index, type.qualifiedName)) continue
                if (param.marked("ValueOnly") && type.identity || param.marked("IdentityOnly") && !type.identity ||
                    param.marked("CStructOnly") && !type.explicitC) continue
                if (limits != StorageBounds() && selected == null) continue
                if (bounds.all { bound ->
                        bound == "kotlin.Any" || type.qualifiedName == bound || type.interfaces.any { it.name == bound } ||
                            klass.superTypes.any { it.classFqName?.asString() == bound }
                    }) choices[type.qualifiedName] = type
            }
            if (choices.isEmpty()) source.fail(param, "no concrete Zig type satisfies the bounds of ${param.name}")
            choices
        }
        // Explicit library requests are exhaustive. For direct calls with
        // multiple parameters avoid constructing an unused Cartesian product.
        fun compatible(tuple: List<KType>) = tuple.indices.all { i ->
            decl.typeParameters[i].superTypes.all bounds@{ bound ->
                val parent = bound.classifierOrNull?.owner as? IrTypeParameter ?: return@bounds true
                val position = decl.typeParameters.indexOf(parent)
                when {
                    position < 0 -> types.typeArguments[parent] == tuple[i]
                    position >= tuple.size -> true
                    else -> tuple[position] == tuple[i]
                }
            }
        }
        fun tuple(names: List<String>): List<KType>? {
            if (names.size < domains.size) return null
            return domains.mapIndexed { i, domain ->
                val name = names[i]
                domain[name] ?: domain.entries.singleOrNull { it.key.substringAfterLast('.') == name }?.value ?: return null
            }.takeIf(::compatible)
        }
        if (selected != null) {
            if (selected.isEmpty()) source.fail(decl, "no type tuples selected for $key")
            usedSelections += key
            return selected.map { names ->
                if (names.size != domains.size) source.fail(decl, "expected ${domains.size} type arguments for $key")
                tuple(names) ?: source.fail(decl, "invalid Zig specialization $key(${names.joinToString()}) for its Kotlin bounds")
            }.distinct()
        }
        if (domains.size > 1) {
            val sites = calls[key].orEmpty()
            val concrete = sites.mapNotNull(::tuple)
            if (concrete.isNotEmpty() && concrete.size == sites.size) return concrete.distinct()
        }
        var combinations = listOf(emptyList<KType>())
        for (domain in domains) {
            combinations = buildList {
                for (prefix in combinations) for (type in domain.values) {
                    val tuple = prefix + type
                    if (compatible(tuple)) add(tuple)
                    if (size > 256) source.fail(decl,
                        "too many automatic instances of $key, select type tuples with --zig-specialize $key=TYPE,...")
                }
            }
            if (combinations.isEmpty()) source.fail(decl, "no compatible Zig specialization for $key")
        }
        return combinations
    }

    private companion object {
        val scalarTypes = linkedMapOf(
            "Int" to Scalar.INT, "Long" to Scalar.LONG, "Boolean" to Scalar.BOOL, "Double" to Scalar.DOUBLE,
            "Float" to Scalar.FLOAT, "Byte" to Scalar.BYTE, "Short" to Scalar.SHORT, "UByte" to Scalar.UBYTE,
            "UShort" to Scalar.USHORT, "UInt" to Scalar.UINT, "ULong" to Scalar.ULONG,
        )
        val zigScalars = mapOf(Scalar.INT to "i32", Scalar.LONG to "i64", Scalar.BOOL to "bool",
            Scalar.FLOAT to "f32", Scalar.DOUBLE to "f64", Scalar.BYTE to "i8", Scalar.UBYTE to "u8",
            Scalar.SHORT to "i16", Scalar.USHORT to "u16", Scalar.UINT to "u32", Scalar.ULONG to "u64")
        val numbers = setOf(Scalar.INT, Scalar.LONG, Scalar.BYTE, Scalar.SHORT, Scalar.FLOAT, Scalar.DOUBLE)
    }
}
