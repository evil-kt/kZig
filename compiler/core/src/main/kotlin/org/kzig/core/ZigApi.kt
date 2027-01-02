package org.kzig.core

sealed interface ZigTarget

/** Names and fields of an imported type. Kotlin owns its physical layout,
 * so conversion always uses field names and symbolic enum tags. */
data class ZigField(val name: String, val type: String, val default: String? = null, val buffer: ZigType? = null)
enum class ZigNominal { STRUCT, ENUM, ERROR, UNION, TAGGED_UNION, VALUE, FACTORY }

/** A path from a public Zig declaration to an anonymous, nested or computed type. */
data class ZigTypePath(val member: String, val function: Boolean, val steps: List<ZigTypeStep> = emptyList())
data class ZigTypeStep(val kind: String, val field: String, val index: Int? = null, val optional: Boolean = false)

data class ZigDeclaration(
    val file: String, val name: String, val location: SourceSpan,
    val fields: List<ZigField>, val entries: List<String>, val typeCount: Int = 0,
    val openTag: String? = null, val nativeKind: ZigNominal? = null,
    val errorOf: String? = null, val typePath: ZigTypePath? = null,
    val lengths: Set<Int> = emptySet(),
)

enum class ZigShape { VALUE, ARRAY, SLICE, POINTER, ARRAY_POINTER, MANY_POINTER }

/** The Zig spelling is kept separately from its Kotlin view. For instance,
 * []const u8 can borrow a ByteArray or encode a String into temporary UTF-8. */
data class ZigType(
    val shape: ZigShape, val element: String, val kotlin: String,
    val readOnly: Boolean = false, val length: Int? = null, val nullable: Boolean = false,
    val comptime: Boolean = false, val lengthParameter: Int? = null, val generic: Int? = null,
) {
    val text get() = kotlin == "String"
    val utf8 get() = text && element == "u8" && !comptime
    val carriesStorage get() = !comptime && shape != ZigShape.VALUE
    val writable get() = carriesStorage && shape != ZigShape.ARRAY && !readOnly
}

/** Provenance visible to the effect and lifetime passes for a concrete
 * signature containing record buffers or indirect references. */
data class ZigTransfers(
    val reads: Set<Int>, val writes: Set<Int>, val retained: Set<Int>,
    val stores: Set<Pair<Int, Int>>,
)

/** Explicit generic arguments can select different signatures with identical
 * runtime parameters. The defaulted guard only disambiguates K2 overloads. */
data class ZigSpecialization(
    val member: String, val bounds: List<String>, val hidden: Map<Int, Int>,
    val lengths: Set<Int>, val parameters: List<String>, val guard: Int,
)

data class ZigImport(
    val file: String, val member: String, val location: SourceSpan,
    val parameters: List<ZigType>, val result: ZigType, val fallible: Boolean,
    /** Zig positions of hidden type arguments, with the corresponding Kotlin type parameter. */
    val typeArguments: Map<Int, Int> = emptyMap(),
    val typeCount: Int = 0,
    /** Primitive arrays are not subtypes of Kotlin Array<T>. */
    val boundElement: String? = null,
    val method: Boolean = false,
    val transfers: ZigTransfers? = null,
    val projected: Boolean = false,
    val lengths: Set<Int> = emptySet(),
    val specialization: ZigSpecialization? = null,
) : ZigTarget {
    val bundled get() = location.module == STDLIB_MODULE
    val copiesResult get() = result.shape == ZigShape.SLICE || result.shape == ZigShape.ARRAY
    val allocates get() = copiesResult || parameters.any { it.utf8 }
    val checksLength get() = parameters.any { it.length != null || it.lengthParameter != null }
    val checksEncoding get() = result.utf8 || parameters.any { it.utf8 }
    val pointerResult get() = result.shape == ZigShape.POINTER
    val mayFail get() = transfers != null || allocates || checksLength || pointerResult || fallible
    val hasStorage get() = transfers != null || result.carriesStorage || parameters.any { it.carriesStorage }
    val aliases = if (!pointerResult) emptyList() else parameters.indices.filter { index ->
        val arg = parameters[index]
        arg.shape == ZigShape.POINTER && arg.kotlin.substringAfter('<').substringBeforeLast('>') ==
            result.kotlin.substringAfter('<').substringBeforeLast('>') && (!arg.readOnly || result.readOnly)
    }
}

fun zigKotlinType(type: String) =
    if (type.startsWith("kotlin.") || type.startsWith("kzig.") || type.startsWith("zig.") || type.startsWith("KzT")) type else "kotlin.$type"

private val importedType = Regex("""\bzig(?:\.[A-Za-z_][A-Za-z_0-9]*)+""")
private fun spelling(type: String) = importedType.replace(zigKotlinType(type)) { match ->
    match.value.split('.').joinToString(".") { "`$it`" }
}

private fun typeParameters(count: Int, annotations: String = "") = if (count == 0) "" else
    (0 until count).joinToString(", ", "<", ">") { "${annotations}KzT$it : kotlin.Any" }

data class ZigFunction(
    val name: String,
    val parameters: List<Pair<String, String>>,
    val result: String,
    val target: ZigTarget,
) {
    val method get() = (target as? ZigImport)?.method == true
    val specialization get() = (target as? ZigImport)?.specialization
    val visibleParameters get() = parameters + listOfNotNull(specialization?.let { "kzt_signature" to "zig.types.N${it.guard}?" })
    fun signature(pkg: String) = "$pkg.$name" +
        visibleParameters.mapIndexed { i, p ->
            (if (method && i == 0) "this:" else "") + zigKotlinType(p.second)
        }.joinToString(",", "(", ")") + ":" + zigKotlinType(result)
}

/** Ordinary Zig modules and the compiler's typed Zig APIs share one signature
 * generator. These files exist only inside the K2/KLIB compilation. */
class ZigHeader(
    val pkg: String, val functions: List<ZigFunction>, types: List<ZigDeclaration> = emptyList(),
    val projected: Boolean = false, val aliases: Map<String, String> = emptyMap(),
) {
    val declarations = types.associateBy { it.name }
    val targets = functions.associate { it.signature(pkg) to it.target }
    val path = "zig-api/" + pkg.replace('.', '/') + ".kt"

    private fun StringBuilder.nativeDeclaration(decl: ZigDeclaration) {
        val name = "`${decl.name}`"
        when (decl.nativeKind) {
            ZigNominal.ENUM, ZigNominal.ERROR -> {
                val parent = if (decl.nativeKind == ZigNominal.ERROR) " : zig.types.ZigError" else ""
                appendLine("enum class $name$parent { " + decl.entries.joinToString(", ") { "`$it`" } + " }")
            }
            ZigNominal.FACTORY -> {
                val params = if (decl.typeCount == 0) "" else (0 until decl.typeCount).joinToString(",", "<", ">") {
                    "KzT$it : " + if (it in decl.lengths) "zig.types.ZigLength" else "kotlin.Any"
                }
                appendLine("class $name$params private constructor()")
            }
            ZigNominal.VALUE -> appendLine("class $name private constructor()")
            ZigNominal.STRUCT -> {
                append("class $name")
                appendLine(decl.fields.joinToString(", ", "(", ")") { "var `${it.name}`: ${spelling(it.type)}" })
            }
            ZigNominal.UNION, ZigNominal.TAGGED_UNION -> {
                val tagged = decl.nativeKind == ZigNominal.TAGGED_UNION
                appendLine("class $name private constructor() : zig.types.ZigUnion<$name> {")
                appendLine("companion object {")
                for (field in decl.fields) {
                    val input = if (field.type == "Unit") "" else "value: " + spelling(field.type)
                    appendLine("fun `${field.name}`($input): $name = kotlin.error(\"Zig union\")")
                }
                appendLine("}")
                for (field in decl.fields) {
                    val suffix = field.name.replaceFirstChar(Char::uppercaseChar)
                    if (tagged) appendLine("val is$suffix: kotlin.Boolean get() = kotlin.error(\"Zig tag\")")
                    val getter = if (tagged) "as$suffix" else "unsafe$suffix"
                    appendLine("fun $getter(): ${spelling(field.type)} = kotlin.error(\"Zig payload\")")
                }
                appendLine("}")
            }
            null -> error("missing Zig declaration kind")
        }
    }

    fun source(module: String): SourceInput {
        val text = buildString {
            appendLine("package " + pkg.split('.').joinToString(".") { "`$it`" })
            // An implementation-only edit must invalidate the verified KLIB output.
            val file = (functions.firstOrNull()?.target as? ZigImport)?.file ?: declarations.values.firstOrNull()?.file
            if (file != null) appendLine("// $file")
            for ((alias, type) in aliases) appendLine("typealias `$alias` = ${spelling(type)}")
            for (decl in declarations.values) {
                val name = "`${decl.name}`"
                if (decl.nativeKind != null) {
                    nativeDeclaration(decl)
                } else if (decl.openTag != null) {
                    // A Kotlin enum would incorrectly allow exhaustive matching.
                    val tag = spelling(decl.openTag)
                    appendLine("data class $name(val rawValue: $tag) {")
                    appendLine("  val isKnown: kotlin.Boolean get() = kotlin.error(\"Zig tag\")")
                    appendLine("  val ordinal: kotlin.Int get() = kotlin.error(\"Zig tag\")")
                    appendLine("  val name: kotlin.String? get() = kotlin.error(\"Zig tag\")")
                    appendLine("  companion object {")
                    appendLine("    fun fromRaw(value: $tag): $name = $name(value)")
                    for (item in decl.entries)
                        appendLine("    val `$item`: $name get() = kotlin.error(\"Zig tag\")")
                    appendLine("  }")
                    appendLine("}")
                } else if (decl.entries.isNotEmpty()) {
                    appendLine("enum class $name { " + decl.entries.joinToString(", ") { "`$it`" } + " }")
                } else {
                    append("data class $name")
                    append(typeParameters(decl.typeCount, "@kzig.AllowAnyBound @kzig.Specialized "))
                    appendLine(decl.fields.joinToString(", ", "(", ")") { field ->
                        "var `${field.name}`: " + spelling(field.type) + (field.default?.let { " = $it" } ?: "")
                    })
                }
            }
            for (fn in functions) {
                if (module == STDLIB_MODULE) append("internal ")
                // The Web KLIB serializer forbids external extensions. Their
                // type-only Kotlin bodies are discarded at the IR handoff.
                val special = fn.specialization
                if (special != null) appendLine("@kotlin.Suppress(\"FINAL_UPPER_BOUND\")")
                append(if (fn.method || special != null) "fun " else "external fun ")
                val count = (fn.target as? ZigImport)?.typeCount ?: 0
                if (count > 0) {
                    val lengths = (fn.target as ZigImport).lengths
                    append((0 until count).joinToString(", ", "<", "> ") { i ->
                        "KzT$i : " + (special?.bounds?.get(i)?.let(::spelling) ?:
                            if (i in lengths) "zig.types.ZigLength" else "kotlin.Any")
                    })
                }
                if (fn.method) append(spelling(fn.parameters.first().second) + ".")
                append("`" + fn.name + "`")
                val parameters = if (fn.method) fn.parameters.drop(1) else fn.visibleParameters
                append(parameters.mapIndexed { i, (name, type) ->
                    "`$name`: ${spelling(type)}" + if (special != null && i == parameters.lastIndex) " = null" else ""
                }.joinToString(", ", "(", ")"))
                append(": " + spelling(fn.result))
                if (fn.method || special != null) append(" = kotlin.error(\"Zig signature\")")
                appendLine()
            }
        }
        return SourceInput(path, text, module)
    }
}
