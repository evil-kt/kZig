@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.name.FqName
import org.kzig.core.*
import org.kzig.ir.*

// Numeric companion receivers in SDK functions (e.g. Float.fromBits) carry no payload.
internal val unsignedNames = mapOf("kotlin.UByte" to Scalar.UBYTE, "kotlin.UShort" to Scalar.USHORT,
    "kotlin.UInt" to Scalar.UINT, "kotlin.ULong" to Scalar.ULONG)
internal val scalarCompanions = setOf("kotlin.Float.Companion", "kotlin.Double.Companion", "kotlin.Char.Companion") +
    unsignedNames.keys.map { "$it.Companion" }

internal class Types(
    private val sources: Map<String, SourceInput>,
    private val values: Set<String>,
    private val modules: ModuleGraph,
    private val zigExports: Set<String> = emptySet(),
) {
    val rules = GenericRules(values)
    private val expanding = mutableListOf<Expansion<IrClass>>()
    var usesSequences = false
        private set
    val declarations = linkedMapOf<IrClass, RecordType>()
    private val properties = mutableMapOf<IrProperty, Field>()
    val packageFields = linkedMapOf<IrProperty, Slot>()
    val initialized = mutableMapOf<RecordType, IrClass>()
    private val fieldDeclarations = mutableMapOf<Field, IrProperty>()
    private val interfaces = mutableMapOf<IrClass, DynamicType>()
    private val names = mutableSetOf<String>()
    val enums = linkedMapOf<IrClass, RecordType>()
    private val atomics = linkedMapOf<AtomicKind, RecordType>()
    private val iterators = linkedMapOf<KType, RecordType>()
    private val generics = linkedMapOf<Pair<IrClass, List<KType>>, RecordType>()
    val exceptions = mutableListOf<ExceptionType>()
    private val exceptionalClasses = mutableMapOf<IrClass, ExceptionType>()
    val exceptionMessages = mutableMapOf<ExceptionType, String>()
    fun isThrowable(klass: IrClass): Boolean =
        klass in exceptionalClasses || ThrowableTypes.builtin(klass.fqNameWhenAvailable?.asString()) != null

    private fun exceptionClass(klass: IrClass): ExceptionType? {
        val fq = klass.fqNameWhenAvailable?.asString() ?: return null
        ThrowableTypes.builtin(fq)?.let { return it }
        exceptionalClasses[klass]?.let { return it }
        if (klass.fileOrNull?.fileEntry?.name !in sources) return null
        val superClass = klass.superTypes.firstOrNull()?.classOrNull?.owner ?: return null
        val parent = exceptionClass(superClass) ?: return null
        val source = sources.getValue(klass.file.fileEntry.name)
        if (klass.declarations.filterIsInstance<IrProperty>().any { !it.isFakeOverride }) {
            source.fail(klass, "throwable fields require a lifetime-safe payload")
        }
        val type = ExceptionType(fq, 100 + exceptions.size, parent)
        val ctor = klass.primaryConstructor ?: source.fail(klass, "throwables need a primary constructor")
        if (klass.declarations.any { it is IrAnonymousInitializer || it is IrConstructor && !it.isPrimary }) {
            source.fail(klass, "custom throwable initialization is not supported")
        }
        val parentInit = (ctor.body as? IrBlockBody)?.statements?.filterIsInstance<IrDelegatingConstructorCall>()?.singleOrNull()
            ?: source.fail(klass, "expected throwable delegation")
        val arguments = parentInit.arguments.filterNotNull()
        val parameters = ctor.parameters
        val literal = (arguments.singleOrNull() as? IrConst)?.value as? String
        val forwards = parameters.isNotEmpty() && arguments.size == parameters.size &&
            arguments.zip(parameters).all { (arg, parameter) -> (arg as? IrGetValue)?.symbol == parameter.symbol }
        val message = parameters.firstOrNull()?.type?.makeNotNull()?.isString() == true
        val cause = parameters.lastOrNull()?.type?.classOrNull?.owner?.let(::isThrowable) == true
        when {
            ctor.parameters.isEmpty() && arguments.isEmpty() -> exceptionMessages[parent]?.let { exceptionMessages[type] = it }
            ctor.parameters.isEmpty() && literal != null -> exceptionMessages[type] = literal
            forwards && parameters.size == 1 && (message || cause) -> Unit
            forwards && parameters.size == 2 && message && cause -> Unit
            else -> source.fail(klass, "throwable constructor must forward a message and/or cause, or supply a fixed message")
        }
        exceptionalClasses[klass] = type
        exceptions += type
        return type
    }

    val dynamicTypes = linkedSetOf<KType>()
    var usesDynamic = false
    var usesRefs = false
    var usesRegions = false
    var usesManual = false
    var diagnostics: Set<IrConstructorCall> = emptySet()
    var usesText = false
    var boxSites = 0
    var virtualCalls = 0
    var typeArguments: Map<IrTypeParameter, KType> = emptyMap()

    fun sourceOf(declaration: IrDeclaration): SourceInput? = sources[declaration.fileOrNull?.fileEntry?.name]
    fun nativeDeclaration(klass: IrClass): ZigDeclaration? =
        modules.zigHeaders[sourceOf(klass)]?.takeIf { it.projected }?.declarations?.get(klass.name.asString())

    fun allRecords(): List<RecordType> = declarations.values + generics.values + atomics.values + enums.values + iterators.values
    fun interfaceOf(klass: IrClass): DynamicType? = interfaces[klass]
    fun generalize(type: KType): KType = if (type.byReference || type is DynamicType) {
        usesDynamic = true
        ANY
    } else type
    fun remember(type: KType) {
        usesDynamic = true
        if (type !is DynamicType) dynamicTypes.add(type)
    }

    fun collect(files: List<IrFile>) {
        diagnostics = sdkDiagnostics(files.filter { sources[it.fileEntry.name]?.module == STDLIB_MODULE })
        for (file in files) {
            val source = sources.getValue(file.fileEntry.name)
            if (source.module == "<builtins>" || modules.zigHeaders[source]?.projected == true) continue
            for (decl in file.declarations) when (decl) {
                is IrSimpleFunction -> if (source !in modules.zigHeaders) rules.declare(decl, source)
                is IrProperty -> if (decl.marked("Inline")) source.fail(decl, "@Inline requires a member field")
            }
            for (klass in file.declarations.filterIsInstance<IrClass>().sortedBy { it.startOffset }) {
                if (klass.kind == ClassKind.ANNOTATION_CLASS || exceptionClass(klass) != null) continue
                val zig = modules.zigHeaders[source]?.declarations?.get(klass.name.asString())
                rules.checkClass(klass, source)
                if (klass.kind == ClassKind.ENUM_CLASS) {
                    enums[klass] = enumShape(klass, source, names).also { it.zigDeclaration = zig }
                    continue
                }
                if (klass.kind == ClassKind.INTERFACE) {
                    if (klass.typeParameters.isNotEmpty()) source.fail(klass, "unsupported generic interface")
                    interfaces[klass] = DynamicType(klass.fqNameWhenAvailable!!.asString())
                    continue
                }
                if (klass.typeParameters.isNotEmpty()) continue
                if (klass.kind != ClassKind.CLASS) {
                    source.fail(klass, "unsupported class declaration ${klass.name}")
                }
                val fq = klass.fqNameWhenAvailable!!.asString()
                val identity = klass.hasAnnotation(FqName("kzig.IdentityClass")) ||
                    (!klass.isData && !klass.isValue && fq !in values)
                val name = unique("K_${fq.replace('.', '_')}", names)
                declarations[klass] = RecordType(
                    name, fq, identity, klass.isData, source.at(klass), klass.hasAnnotation(FqName("kzig.CStruct")),
                    mustAuto = klass.marked("MustAuto"), bounds = klass.limits(source),
                ).also { it.zigDeclaration = zig }
            }
        }
        for ((klass, record) in declarations) collectFields(klass, record)
    }

    private fun collectFields(klass: IrClass, record: RecordType) {
        val source = sources.getValue(klass.file.fileEntry.name)
        for (superType in klass.superTypes.filterNot { it.isAny() }) {
            if (superType.classOrNull?.owner?.fqNameWhenAvailable?.asString() == "kotlin.Comparable") {
                val self = (superType as? IrSimpleType)?.arguments?.singleOrNull()?.typeOrNull
                if (self?.classOrNull?.owner != klass || self.isNullable() || klass.typeParameters.isNotEmpty()) {
                    source.fail(klass, "Comparable requires the same concrete class as its argument")
                }
                // K2 checks the override. Generic extrema call it directly
                // on a concrete instance and never erase it to an interface.
                continue
            }
            val target = interfaces[superType.classOrNull?.owner]
                ?: source.fail(klass, "unsupported superclass of $record")
            record.interfaces.add(target)
            fun parentInterfaces(i: IrClass) {
                for (parent in i.superTypes) {
                    val base = parent.classOrNull?.owner ?: continue
                    if (record.interfaces.add(interfaces[base] ?: continue)) parentInterfaces(base)
                }
            }
            parentInterfaces(superType.classOrNull!!.owner)
        }
        val ctor = klass.primaryConstructor
        if (ctor == null && klass.constructors.none()) source.fail(klass, "missing constructor in $record")
        val fields = klass.declarations.filterIsInstance<IrProperty>().filterNot {
            it.isFakeOverride || record.zigDeclaration?.openTag != null && it.backingField == null
        }
        val parameters = ctor?.parameters.orEmpty().filter { it.kind == IrParameterKind.Regular }
        for (property in fields.sortedBy { it.startOffset }) {
            if (property.isLateinit || property.isDelegated) source.fail(property, "unsupported deferred property in $record")
            val storage = property.backingField
            if (storage == null) {
                if (property.getter?.customAccessor() == true) continue
                source.fail(property, "missing backing storage for ${property.name}")
            }
            val initializer = storage.initializer?.expression as? IrGetValue
            val primary = initializer?.origin == IrStatementOrigin.INITIALIZE_PROPERTY_FROM_PARAMETER
            val type = resolve(storage.type, source, property)
            if (type == Scalar.UNIT || type == Scalar.NEVER || type is ExceptionType ||
                type is OptionalType && type.payload is ExceptionType) source.fail(property, "invalid field type $type")
            val field = Field(property.name.asString(), type, property.isVar, source.at(property), primary,
                rules.inlineDepth(klass, property, source))
            fieldDeclarations[field] = property
            if (klass.typeParameters.isEmpty()) properties[property] = field
            record.fields += field
        }
        val needsInitialization = ctor == null || klass.declarations.any { it is IrAnonymousInitializer } ||
            record.fields.any { !it.primary } || parameters.size != record.fields.size
        if (needsInitialization) {
            initialized[record] = klass
        }
    }

    fun checkField(field: Field, access: SourceSpan, writing: Boolean = false) {
        val property = fieldDeclarations[field] ?: return
        modules.check(access, field.source, property, field.name)
        val accessor = if (writing) property.setter else property.getter
        accessor?.let { modules.check(access, field.source, it, field.name) }
    }

    fun checkDeclaration(target: IrDeclarationWithVisibility, access: SourceSpan, name: String) {
        val input = sources[target.fileOrNull?.fileEntry?.name] ?: return
        modules.check(access, input.at(target), target, name)
    }

    fun field(target: IrSimpleFunction): Field? = if (target.customAccessor()) null else
        target.correspondingPropertySymbol?.owner?.let(properties::get)

    fun erasedArguments(formals: List<IrTypeParameter>, args: List<KType>): List<KType> =
        args.mapIndexed { i, type ->
            if (formals[i].marked("Erased")) ANY.also { usesDynamic = true } else type
        }

    fun exportedInstance(klass: IrClass, args: List<KType>, source: SourceInput): RecordType {
        val use = rules.use(klass, args, source.at(klass), List(args.size) { null }, emptyMap())
        return instance(klass, erasedArguments(klass.typeParameters, args), null, source, klass).also { use?.record = it }
    }

    private fun instance(klass: IrClass, args: List<KType>, raw: IrSimpleType?, from: SourceInput, at: IrElement): RecordType {
        val key = klass to args
        generics[key]?.let { return it }
        val step = expansion(klass, args, raw?.arguments?.map { it.typeOrNull } ?: List(args.size) { null }, expanding, from, at)
        val fq = klass.fqNameWhenAvailable!!.asString()
        val name = unique("K_" + fq.replace('.', '_') + args.joinToString("_", "_") { it.name.replace('.', '_') }, names)
        val pair = fq == "kotlin.Pair"
        val source = if (pair) from else sources[klass.fileOrNull?.fileEntry?.name]
            ?: from.fail(at, "unsupported library type $fq")
        val record = RecordType(name, "$fq<${args.joinToString { it.describeType() }}>",
            !pair && (!klass.isData && !klass.isValue && fq !in values || klass.hasAnnotation(FqName("kzig.IdentityClass"))),
            pair || klass.isData, if (pair) from.at(at) else source.at(klass), klass.hasAnnotation(FqName("kzig.CStruct")),
            mustAuto = klass.marked("MustAuto"), bounds = klass.limits(source), arguments = args)
        record.zigDeclaration = modules.zigHeaders[source]?.declarations?.get(klass.name.asString())
        if (record.zigDeclaration != null) for (arg in args) checkZigArgument(arg, from, at)
        generics[key] = record
        if (pair) {
            record.fields += Field("first", args[0], false, record.source)
            record.fields += Field("second", args[1], false, record.source)
        } else {
            val outer = typeArguments
            expanding.add(step)
            try {
                typeArguments = klass.typeParameters.zip(args).toMap()
                collectFields(klass, record)
            } finally {
                expanding.removeLast()
                typeArguments = outer
            }
        }
        return record
    }

    fun isIterator(type: KType) = type is RecordType && type in iterators.values

    private fun iterator(element: KType, location: SourceSpan): RecordType = iterators.getOrPut(element) {
        usesSequences = true
        // Iterator aliases share a cursor. A list view retains the backing
        // owner, including a reverse view or a projected read-only list.
        val name = unique("K_Iterator_" + element.name.replace('.', '_'), names)
        RecordType(name, "kotlin.collections.Iterator<${element.name}>", identity = true,
            data = false, location, explicitC = false).also {
            it.fields += Field("owner", SequenceType(element, SequenceKind.LIST), false, location)
            it.fields += Field("cursor", Scalar.INT, true, location)
        }
    }

    private fun nullable(inner: KType, source: SourceInput, at: IrElement): KType = when {
        inner is RecordType && inner.identity || inner is DynamicType -> inner
        inner is Scalar && inner.bytes > 0 || inner == TextType || inner is RecordType ||
            inner is SequenceType || inner is ExceptionType -> OptionalType(inner)
        else -> source.fail(at, "unsupported nullable type $inner")
    }

    fun resolve(type: IrType, source: SourceInput, at: IrElement): KType {
        val param = (type as? IrSimpleType)?.classifier?.owner as? IrTypeParameter
        if (param != null) {
            val value = typeArguments[param] ?: source.fail(at, "unbound type ${param.name}")
            return when (type.nullability) {
                SimpleTypeNullability.MARKED_NULLABLE -> when (value) {
                    is RefType -> value.copy(nullable = true)
                    is OptionalType -> value
                    else -> nullable(value, source, at)
                }
                SimpleTypeNullability.DEFINITELY_NOT_NULL -> when (value) {
                    is RefType -> value.copy(nullable = false)
                    is OptionalType -> value.payload
                    else -> value
                }
                else -> value
            }
        }
        type.classOrNull?.owner?.let { checkDeclaration(it, source.at(at), it.name.asString()) }
        projection(type, source, at)?.let { return it }
        if (type.isNullable()) {
            val identity = declarations[type.classOrNull?.owner]
            if (identity?.identity == true) return identity
            if (RefKind.entries.none { it.fq == type.classOrNull?.owner?.fqNameWhenAvailable?.asString() }) {
                return nullable(resolve(type.makeNotNull(), source, at), source, at)
            }
        }
        enums[type.classOrNull?.owner]?.let { return it }
        val name = type.classOrNull?.owner?.fqNameWhenAvailable?.asString()
        AtomicKind.entries.firstOrNull { it.kotlinName == name }?.let { kind ->
            return atomics.getOrPut(kind) {
                val className = unique("K_" + kind.kotlinName.replace('.', '_'), names)
                val site = source.at(at)
                RecordType(className, kind.kotlinName, identity = true, data = false, site, explicitC = false, atomic = kind)
                    .also { it.fields += Field("word", kind.scalar, mutable = true, site) }
            }
        }
        if (type.isScopeToken()) source.fail(at, "MemoryScope is a compile-time target and cannot be stored or returned")
        if (name == "kzig.ArenaComplete") source.fail(at, "ArenaComplete must be consumed immediately by arena { ... }.complete { ... }")
        unsignedNames[name]?.let { return it }
        if (name in scalarCompanions) return Scalar.UNIT
        if (name == "kotlin.String" || name == "kotlin.CharSequence") return TextType.also { usesText = true }
        if (name == "kzig.stdlib.kotlin.OutOfMemoryError" &&
            type.classOrNull?.owner?.let(::sourceOf)?.module == STDLIB_MODULE) return ThrowableTypes.memory
        ThrowableTypes.builtin(name)?.let { return it }
        exceptionalClasses[type.classOrNull?.owner]?.let { return it }
        val ref = RefKind.entries.firstOrNull { it.fq == name }
        if (ref != null) {
            usesRefs = true
            val arg = (type as IrSimpleType).arguments.singleOrNull()?.typeOrNull
                ?: source.fail(at, "reference requires a concrete target")
            return RefType(resolve(arg, source, at), ref, nullable = type.isNullable())
        }
        if (name in iteratorInterfaces) {
            val arg = (type as IrSimpleType).arguments.singleOrNull()?.typeOrNull
                ?: source.fail(at, "an iterator needs a known element type")
            return iterator(resolve(arg, source, at), source.at(at))
        }
        primitiveIterators[name]?.let { return iterator(it, source.at(at)) }
        val kind = when (name) {
            "kotlin.Array", "kotlin.IntArray", "kotlin.ByteArray", "kotlin.CharArray", "kotlin.LongArray",
            "kotlin.BooleanArray", "kotlin.DoubleArray", "kotlin.FloatArray", "kotlin.ShortArray" -> SequenceKind.ARRAY
            "kotlin.collections.ArrayList", "java.util.ArrayList" -> SequenceKind.ARRAY_LIST
            "kotlin.collections.List", "kotlin.enums.EnumEntries", "kotlin.collections.Collection",
            "kotlin.collections.Iterable" -> SequenceKind.LIST
            "kotlin.collections.MutableList", "kotlin.collections.MutableCollection" -> SequenceKind.MUTABLE_LIST
            else -> null
        }
        if (kind != null) {
            usesSequences = true
            val element = when (name) {
                "kotlin.IntArray" -> Scalar.INT
                "kotlin.ByteArray" -> Scalar.BYTE
                "kotlin.CharArray" -> Scalar.CHAR
                "kotlin.LongArray" -> Scalar.LONG
                "kotlin.BooleanArray" -> Scalar.BOOL
                "kotlin.DoubleArray" -> Scalar.DOUBLE
                "kotlin.FloatArray" -> Scalar.FLOAT
                "kotlin.ShortArray" -> Scalar.SHORT
                else -> {
                    val arg = (type as IrSimpleType).arguments.singleOrNull()?.typeOrNull
                        ?: source.fail(at, "unsupported star-projected sequence")
                    resolve(arg, source, at)
                }
            }
            return SequenceType(element, kind)
        }
        return when {
            type.isAny() -> ANY.also { usesDynamic = true }
            type.isInt() -> Scalar.INT
            type.isBoolean() -> Scalar.BOOL
            type.isByte() -> Scalar.BYTE
            type.isShort() -> Scalar.SHORT
            type.isChar() -> Scalar.CHAR
            type.isLong() -> Scalar.LONG
            type.isFloat() -> Scalar.FLOAT
            type.isDouble() -> Scalar.DOUBLE
            type.isUnit() -> Scalar.UNIT
            type.isNothing() -> Scalar.NEVER
            else -> {
                val klass = type.classOrNull?.owner ?: source.fail(at, "unsupported type ${type.render()}")
                interfaces[klass]?.let { usesDynamic = true; return it }
                val result = if (klass.typeParameters.isNotEmpty() && type is IrSimpleType) {
                    val actual = type.arguments.map { arg ->
                        resolve(arg.typeOrNull ?: source.fail(at, "unsupported star projection"), source, at)
                    }
                    val use = rules.use(klass, actual, source.at(at), type.arguments.map { it.typeOrNull }, typeArguments)
                    // Zig factories distinguish concrete object types even when Kotlin
                    // would ordinarily share an erased representation.
                    val exported = zigExports.isNotEmpty() && klass.fileOrNull?.packageFqName?.asString() in zigExports &&
                        sourceOf(klass)?.module == "main"
                    val args = actual.mapIndexed { i, arg ->
                        when (use?.declaration?.parameters?.get(i)?.policy) {
                            RepresentationPolicy.SPECIALIZED -> arg
                            RepresentationPolicy.ERASED -> ANY.also { usesDynamic = true }
                            else -> if (exported) arg else generalize(arg)
                        }
                    }
                    instance(klass, args, type, source, at).also { use?.record = it }
                } else declarations[klass] ?: source.fail(at, "unsupported type ${type.render()}")
                if (name == "kotlin.Pair") return result
                modules.check(source.at(at), result.source, klass, result.qualifiedName)
                result
            }
        }
    }
}
