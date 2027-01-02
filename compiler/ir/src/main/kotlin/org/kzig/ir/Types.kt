package org.kzig.ir

import org.kzig.core.SourceSpan

sealed interface KType { val name: String }

enum class Scalar(val bytes: Int) : KType {
    BYTE(1), SHORT(2), CHAR(2), INT(4), LONG(8), FLOAT(4), DOUBLE(8), BOOL(1), UNIT(0), NEVER(0),
    UBYTE(1), USHORT(2), UINT(4), ULONG(8),
}

val KType.unsigned: Boolean get() = this == Scalar.UBYTE || this == Scalar.USHORT || this == Scalar.UINT || this == Scalar.ULONG

class RecordType(
    override val name: String,
    val qualifiedName: String,
    val identity: Boolean,
    val data: Boolean,
    val source: SourceSpan,
    val explicitC: Boolean,
    val atomic: AtomicKind? = null,
    val enumNames: List<String> = emptyList(),
    val mustAuto: Boolean = false,
    val bounds: StorageBounds = StorageBounds(),
    val arguments: List<KType> = emptyList(),
) : KType {
    /** Non-null only for types created from verified Zig headers. */
    var zigDeclaration: org.kzig.core.ZigDeclaration? = null
    /** Keep restricted constructors and backing fields behind Kotlin accessors. */
    var opaqueZigExport = false
    val enumeration: Boolean get() = enumNames.isNotEmpty()
    val fields = mutableListOf<Field>()
    val dataFields: List<Field> get() = fields.filter { it.primary }
    val interfaces = mutableSetOf<DynamicType>()
    var cReason: String? = null
    val cLayout: Boolean get() = cReason != null
    lateinit var layout: Layout
    override fun toString() = qualifiedName
}

class Field(
    val name: String, val type: KType, val mutable: Boolean, val source: SourceSpan,
    val primary: Boolean = true,
    val inlineDepth: Int? = null,
    private val expandedPath: List<Field>? = null,
) {
    val path: List<Field> get() = expandedPath ?: listOf(this)
}

data class Layout(
    val size: Int,
    val alignment: Int,
    val physical: List<Field>,
    val offsets: Map<Field, Int>,
    /** Byte offsets of strong slots including those held inside inline records. */
    val scan: List<Int>,
) {
    val paths = physical.associateBy { it.path }
    val flattened = physical.any { it.path.size > 1 }
}

/** Record layout describes user data. Only an identity object has this
 * enclosing allocation. The GC can round it up further to a size class. */
data class ObjectLayout(
    val typeId: Int, val headerSize: Int, val payloadOffset: Int,
    val size: Int, val alignment: Int, val scan: List<Int>, val monitorOffset: Int?,
)

fun Program.objectLayout(record: RecordType): ObjectLayout {
    require(record.identity)
    val data = record.layout
    val header = if (record in headerlessTypes) 0 else 4
    // Even headerless stack locals need two free address bits.
    val alignment = maxOf(4, data.alignment)
    val start = if (header == 0) 0 else alignment
    val end = Math.addExact(start, data.size)
    val monitor = if (record in monitorTypes) end else null
    val bytes = if (monitor == null) end else Math.addExact(end, 1)
    val size = Math.addExact(bytes, alignment - 1) and -alignment
    return ObjectLayout(typeIds.getValue(record), header, start, size, alignment,
        data.scan.map { it + start }, monitor)
}

fun Program.describeLayouts(): String = records.joinToString("\n") { record ->
    val layout = record.layout
    val semantics = if (record.enumeration) "enum" else if (record.identity) "identity" else "value"
    val mode = record.cReason?.let { "C ($it)" } ?: "adaptive"
    val fields = layout.physical.sortedBy { record.fields.indexOf(it.path.first()) }
        .joinToString { "${it.name}@${layout.offsets.getValue(it)}" }
    val instance = if (!record.identity) "" else with(objectLayout(record)) {
        " typeId=$typeId header=$headerSize payloadOffset=$payloadOffset objectSize=$size objectAlign=$alignment objectScan=$scan"
    }
    "${record.qualifiedName} $semantics $mode size=${layout.size} align=${layout.alignment} " +
        "fields=[$fields] scan=${layout.scan}$instance"
}

enum class SequenceKind { ARRAY, ARRAY_LIST, LIST, MUTABLE_LIST }
data class SequenceType(val element: KType, val kind: SequenceKind) : KType {
    override val name = "${kind.name}_${element.name}"
}

/** Values cross an erased boundary as a copy. Identity objects keep their address. */
data class DynamicType(override val name: String) : KType
val ANY = DynamicType("kotlin.Any")

val KType.byReference: Boolean get() = (this is RecordType && identity) || this is SequenceType

data class SpecializationStats(
    val valueInstances: Int,
    val erasedInstances: Int,
    val boxSites: Int,
    val virtualCalls: Int,
    val logicalFunctions: Int = 0,
    val emittedFunctions: Int = 0,
    val reusedFunctions: Int = 0,
)

enum class RefKind(val fq: String) {
    READ_ONLY("kzig.ReadOnlyRef"), REF("kzig.Ref"), ARENA("kzig.ArenaRef"), MEMORY("kzig.MemoryRef"),
    GLOBAL("kzig.GlobalMemoryRef"), SELF_HOST("kzig.SelfHostMemoryRef"),
}

data class RefType(val value: KType, val kind: RefKind, val nullable: Boolean = false) : KType {
    override val name = "${kind.name}_${value.name}"
    val readOnly get() = kind == RefKind.READ_ONLY
    val mayHoldRoot: Boolean get() = value is RecordType && value.identity &&
        kind != RefKind.SELF_HOST && kind != RefKind.ARENA
    fun canViewAs(target: RefType): Boolean = value == target.value && when (target.kind) {
        RefKind.READ_ONLY -> true
        RefKind.REF -> !readOnly
        RefKind.MEMORY -> kind in setOf(RefKind.SELF_HOST, RefKind.GLOBAL, RefKind.MEMORY)
        else -> kind == target.kind
    }
}

/** Nullable inline values have their own storage. Identity references already
 * have a null representation and do not need this wrapper. */
data class OptionalType(val payload: KType) : KType {
    override val name = "Optional_${payload.name}"
    override fun toString() = "$payload?"
}

/** Zig evaluates named discriminants, including expressions and implicit
 * values. Kotlin retains the exact signedness and width of the backing word. */
data class ZigEnumTag(val owner: RecordType, val member: String)

data object TextType : KType { override val name = "STRING" }
enum class TextOp(val allocates: Boolean = true) {
    LENGTH(false), GET(false), EMPTY(false), BLANK(false), PARSE(false), COMPARE(false),
    DYNAMIC, TRIM, CONCAT, PART, CHARS, FROM_CHARS, READ_UTF8, WRITE_UTF8, SCALAR,
}
data class TextCall(val op: TextOp, val args: List<Expression>, override val type: KType, val location: SourceSpan) : Expression

val SequenceType.projectsElements: Boolean get() = kind == SequenceKind.LIST && element is DynamicType
