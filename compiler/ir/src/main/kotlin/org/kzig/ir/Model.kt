package org.kzig.ir

import org.kzig.core.SourceSpan
import org.kzig.core.Profile
import org.kzig.core.MachineOp

/** Transient decisions consumed by the emitter. No serialization contract. */
data class KotlinEntry(
    val name: String, val symbol: String, val nullability: HandleNullability,
    val arguments: List<KType> = emptyList(),
    val declaration: Int = 0,
    val defaults: Int = 0,
    /** Concrete identities of erased class arguments (-1 for the result). */
    val views: Map<Int, List<KType>> = emptyMap(),
)

fun List<KotlinEntry>.hasOverloads() =
    groupBy { it.name }.values.any { variants -> variants.any { it.declaration != variants.first().declaration } }

data class KotlinClass(
    val name: String, val record: RecordType, val members: List<KotlinEntry>,
    val arguments: List<KType> = record.arguments,
)

data class KotlinModule(
    val functions: List<KotlinEntry>, val classes: List<KotlinClass>,
    val constants: Map<String, String> = emptyMap(),
) {
    val entries = functions + classes.flatMap { it.members }
}

/** Identity objects share kzt_Ref storage with their nullable view. Keep
 * the Kotlin signature's nullability at the public handle boundary. */
data class HandleNullability(val parameters: Set<Int>, val result: Boolean)

data class Program(
    val functions: List<PhysicalFunction>,
    val records: List<RecordType> = emptyList(),
    val usesSequences: Boolean = false,
    val usesDynamic: Boolean = false,
    val usesRefs: Boolean = false,
    val usesRegions: Boolean = false,
    val usesManual: Boolean = false,
    val usesText: Boolean = false,
    val dynamicTypes: List<KType> = emptyList(),
    val exceptions: List<ExceptionType> = emptyList(),
    val effects: Map<String, Effects> = emptyMap(),
    val profile: Profile = Profile(),
    val capabilities: Map<String, String> = emptyMap(),
    val stats: SpecializationStats = SpecializationStats(0, 0, 0, 0),
    val usesOptional: Boolean = false,
    val monitorTypes: Set<RecordType> = emptySet(),
    val snapshotTypes: List<KType> = emptyList(),
    /** Optional precise allocator parameters for code scoped to fixed arenas. */
    val callerAllocators: Set<String>? = null,
    val sequenceTypes: Set<SequenceType> = emptySet(),
    /** Whole-program proof: all instances are unobserved stack temporaries. */
    val headerlessTypes: Set<RecordType> = emptySet(),
    val genericUses: List<GenericUse> = emptyList(),
    val genericSummaries: List<GenericSummary> = emptyList(),
    val implementations: Map<String, String> = emptyMap(),
    val fieldReaders: Map<String, Int> = emptyMap(),
    val specializationDiagnostics: List<org.kzig.core.Diagnostic> = emptyList(),
    val projectedMethods: Map<ProjectedMethod,String> = emptyMap(),
    val dependencyPlan: DependencyPlan? = null,
    val genericDependencies: GenericDependencies? = null,
    val logicalFunctions: List<LogicalFunction> = emptyList(),
    val instantiations: InstantiationStats = InstantiationStats(),
    val specializationRegions: RegionReport? = null,
    val regionSelection: RegionSelection? = null,
    val extractedRegions: List<ExtractedRegion>? = null,
    val kotlinModules: Map<String, KotlinModule> = emptyMap(),
    val packageFields: List<Let> = emptyList(),
) {
    /** One closed-program namespace. Record IDs also identify typed global
     * roots. A scalar box and a record with identical bytes remain distinct. */
    val typeIds: Map<KType, Int> by lazy {
        val types = linkedSetOf<KType>()
        types.addAll(records)
        types.addAll(dynamicTypes)
        types.addAll(sequenceTypes)
        types.withIndex().associate { (index, type) -> type to (index + 1) }
    }
    val interfaceIds: Map<DynamicType, Int> by lazy {
        records.flatMap { it.interfaces }.distinct().sortedBy { it.name }
            .withIndex().associate { (index, type) -> type to (index + 1) }
    }
    val kotlinEntries by lazy { kotlinModules.values.flatMap { it.entries }.mapTo(linkedSetOf()) { it.symbol } }
    val kotlinClasses by lazy { kotlinModules.values.flatMap { it.classes }.associateBy { it.record } }
    val entry: Function? get() = functions.singleOrNull { it.entry }
    val bySymbol by lazy { functions.associateBy { it.symbol } }
    val traces: Boolean get() = profile.stackTraces && throwing.isNotEmpty()
    val sharedGc: Boolean get() = "shared" in capabilities || "managed-exports" in capabilities || "zig-closures" in capabilities
    val localGc: Boolean get() = "local-gc" in capabilities || sharedGc
    val throwing: Set<String> by lazy {
        val users = functions.filter { it.mayFail || it.allocates }.mapTo(mutableSetOf()) { it.symbol }
        do {
            val changed = functions.filter { fn -> fn.calls.any { it in users } }.map { it.symbol }
        } while (users.addAll(changed))
        users
    }
    val allocatorArguments: Set<String> get() = callerAllocators ?: allocatorUsers
    val allocatorUsers: Set<String> by lazy {
        val users = functions.filter { it.allocates }.mapTo(mutableSetOf()) { it.symbol }
        do {
            val changed = functions.filter { fn -> fn.calls.any { it in users } }.map { it.symbol }
        } while (users.addAll(changed))
        users
    }
}
enum class Linkage(val imported: Boolean, val cAbi: Boolean) {
    EXPORT(false, true), EXTERNAL(true, true), INTERNAL(false, false), ZIG(true, false),
}


/** Non-generic functions are also physical. Keep the short spelling inside existing passes. */
typealias Function = PhysicalFunction

data class PhysicalFunction(
    val symbol: String,
    val linkage: Linkage,
    val parameters: List<Slot>,
    val result: KType,
    val location: SourceSpan,
    val body: List<Statement>,
    val calls: Set<String> = emptySet(),
    val allocates: Boolean = false,
    val member: Boolean = false,
    val noEscape: Boolean = false,
    val isolated: Boolean = false,
    val mayFail: Boolean = false,
    val entry: Boolean = false,
    val temporary: Boolean = false,
    val stackSlots: List<String> = emptyList(),
    val sourceName: String = symbol,
    val tasks: List<TaskPlan> = emptyList(),
    val worker: Boolean = false,
    val constraints: List<ConstraintSite> = emptyList(),
    /** Residual preconditions on this function after checking all concrete calls. */
    val requiresNonGc: Set<AllocationEffect> = emptySet(),
    val requiresNonShared: Set<AllocationEffect> = emptySet(),
    val requiresNonRoot: Set<AllocationEffect> = emptySet(),
    val instance: GenericUse? = null,
    /** Post-substitution signature, including templates supplied by the SDK. */
    val genericArguments: List<KType> = emptyList(),
    val extracted: ExtractedRegion? = null,
    val zigImport: org.kzig.core.ZigImport? = null,
    /** Lexical slots supplied by a scoped callback or an owned closure environment. */
    val captures: List<Slot> = emptyList(),
    val cLambda: Boolean = false,
    val persistentCallback: Boolean = false,
)

/** Slots use identity so an inner binding cannot overwrite its shadowed name. */
class Slot(val name: String, val type: KType, val mutable: Boolean = false, val source: SourceSpan? = null) {
    /** Compiler-generated receiver temps are aliases for addressable value fields. */
    var alias: Expression? = null
    var completion: SourceSpan? = null
    var stack = false
    var receiver = false
    var readOnly = (type as? RefType)?.readOnly == true
    var cBuffer = false
    var addressTaken = false
    var promoted = false
    var closureCell = false
    var refSource: Expression? = null
    var read = false
    var written = false
}

sealed interface Statement
data class Return(val value: Expression, val location: SourceSpan) : Statement
data class Let(val slot: Slot, val initializer: Expression?) : Statement
data class Assign(val slot: Slot, val value: Expression, val location: SourceSpan) : Statement
data class Evaluate(val value: Expression) : Statement
data class SetField(val field: Field, val receiver: Expression, val value: Expression, val location: SourceSpan) : Statement
data class Branch(val arms: List<Pair<Expression, List<Statement>>>) : Statement
data class Loop(val condition: Expression, val body: List<Statement>, val testAfter: Boolean) : Statement
data class IntRangeLoop(
    val slot: Slot, val first: Expression, val last: Expression, val inclusive: Boolean,
    val down: Boolean, val body: List<Statement>,
) : Statement
sealed interface Jump : Statement {
    data object BREAK : Jump
    data object CONTINUE : Jump
    data class Inline(val id: Int) : Jump
}

sealed interface Expression { val type: KType }
data class Read(val slot: Slot) : Expression { override val type get() = slot.type }
data class Literal(val value: Any, override val type: KType) : Expression
/** A private, read-only SDK lookup table emitted into the program's static data. */
data class IntTable(val elements: List<Int>) : Expression {
    override val type = SequenceType(Scalar.INT, SequenceKind.ARRAY)
}
data class Convert(val value: Expression, override val type: KType) : Expression
data class Construct(override val type: RecordType, val values: List<Expression>, val location: SourceSpan) : Expression {
    var stack = false
    var manual = false
}
data class Copy(val receiver: Expression, val values: List<Expression?>, override val type: RecordType) : Expression
data class GetField(val field: Field, val receiver: Expression) : Expression {
    override val type get() = field.type
}
data class Equal(val left: Expression, val right: Expression, val byIdentity: Boolean, val ieee: Boolean = false) : Expression {
    override val type = Scalar.BOOL

    /** Identity only compares handle bits, except for erased enum values.
     * Null comparisons never need to inspect an object header. */
    fun readsStorage(program: Program): Boolean {
        if (left === NullRef || right === NullRef || left is EmptyBox || right is EmptyBox) return false
        return !byIdentity || left.type is DynamicType && program.dynamicTypes.any { it is RecordType && it.enumeration }
    }
}
data class IntegerLiteral(val value: Int) : Expression { override val type = Scalar.INT }
data class BooleanLiteral(val value: Boolean) : Expression { override val type = Scalar.BOOL }
data object UnitValue : Expression { override val type = Scalar.UNIT }
data class Call(
    private val requested: String, val arguments: List<Expression>, override val type: KType, val location: SourceSpan,
    val logical: LogicalFunction? = null,
    val zig: org.kzig.core.ZigImport? = null,
) : Expression {
    /** Effects and lifetime checks follow the physical graph. The call boundary
     * retains the nominal argument and result types for checking and repacking. */
    val symbol: String get() = logical?.implementation ?: requested
}
data class Binary(
    val op: Operator, val left: Expression, val right: Expression, override val type: KType,
) : Expression
data class Unary(val op: UnaryOp, val value: Expression, override val type: KType) : Expression
data class Choice(
    val arms: List<Pair<Expression, Expression>>, override val type: KType,
) : Expression
data class Block(
    val statements: List<Statement>, val value: Expression, val inlineSite: SourceSpan? = null,
    val inlineTarget: Int? = null,
    /** Only the expanded body is subject to callee constraints. Inputs are evaluated by the caller. */
    val inlineConstraints: List<ConstraintSite> = emptyList(),
) : Expression {
    override val type get() = value.type
}
data class Exit(val statement: Statement) : Expression { override val type = Scalar.NEVER }

enum class Operator {
    ADD, SUBTRACT, MULTIPLY, DIVIDE, REMAINDER, LT, LE, GT, GE, EQ,
    BIT_AND, BIT_OR, BIT_XOR, SHL, SHR, USHR,
}
enum class UnaryOp { NEGATE, NOT, INV }
data class MachineCall(val op: MachineOp, val args: List<Expression>, override val type: Scalar) : Expression

data class NewSequence(
    override val type: SequenceType,
    val size: Expression,
    val location: SourceSpan,
    val elements: List<Expression>? = null,
    val index: Slot? = null,
    val initializer: Expression? = null,
) : Expression

enum class SequenceOp { GET, SET, REPLACE, ADD, SIZE, REVERSE, COPY, STRIDE }
data class SequenceCall(
    val op: SequenceOp,
    val location: SourceSpan,
    val args: List<Expression>,
    override val type: KType,
    val boundsFailure: ExceptionType = ThrowableTypes.arrayBounds,
) : Expression

data class Pack(val value: Expression, override val type: DynamicType) : Expression
data class EmptyBox(override val type: DynamicType) : Expression
enum class CastMode { REQUIRED, NULLABLE, SAFE }
data class Unpack(
    val value: Expression, override val type: KType, val mode: CastMode = CastMode.REQUIRED,
    val sourceNullable: Boolean = true,
    val implicitReference: Boolean = false,
) : Expression {
    val target get() = (type as? OptionalType)?.payload ?: type
    /** Set by representation checking after collecting all field initializers. */
    var provenReference = false
}
data class TypeTest(val value: Expression, val target: KType, val acceptsNull: Boolean = false) : Expression {
    override val type = Scalar.BOOL
    /** A null check can inspect the handle. A dynamic type test reads the object. */
    val readsHeader get() = value.type is DynamicType && target != ANY
}
data class VirtualCall(
    val args: List<Expression>,
    val targets: Map<RecordType, String>,
    val location: SourceSpan,
    override val type: KType,
) : Expression

data class Address(
    val storage: Expression, override val type: RefType, val location: SourceSpan,
    val direct: Boolean,
) : Expression
data class Deref(val reference: Expression, override val type: KType) : Expression
data class ReadOnly(val reference: Expression, override val type: RefType) : Expression
data class SetRef(val reference: Expression, val value: Expression, val location: SourceSpan) : Statement

enum class RegionKind { ARENA, STRICT, LOCAL, GLOBAL, MANUAL }
data class Snapshot(val source: Expression, val binding: Slot)
data class Region(
    val kind: RegionKind,
    val body: Expression,
    val capacity: Int,
    val buffer: Expression?,
    val result: Slot?,
    val complete: Expression?,
    val location: SourceSpan,
    override val type: KType,
    val snapshot: Snapshot? = null,
) : Expression

enum class ManualOp { ALLOC, ATTACH, FREE }
data class Manual(
    val op: ManualOp, val argument: Expression, override val type: KType, val location: SourceSpan,
) : Expression

data object NullRef : Expression { override val type = RefType(Scalar.UNIT, RefKind.REF) }
data class MakeOptional(override val type: OptionalType, val value: Expression? = null) : Expression
data class RequirePresent(val value: Expression, val checked: Boolean = true) : Expression {
    override val type get() = (value.type as? OptionalType)?.payload ?: value.type
}
enum class GcOp { COLLECT, LIVE, COLLECTIONS }
data class LocalGc(val op: GcOp, val location: SourceSpan) : Expression { override val type = Scalar.INT }

enum class SharedOp {
    ROOT, OPEN, TOKEN, RELEASE, COLLECT, LIVE, WEAK, OPEN_WEAK, RELEASE_WEAK;

    val weak get() = this == WEAK || this == OPEN_WEAK || this == RELEASE_WEAK
    val changesRoots get() = this == ROOT || this == RELEASE || this == WEAK || this == RELEASE_WEAK
}
data class Shared(
    val op: SharedOp, val argument: Expression?, override val type: KType,
    val subject: RecordType?, val location: SourceSpan,
) : Expression

data class ReadLine(val nullable: Boolean, val location: SourceSpan) : Expression {
    override val type = if (nullable) OptionalType(TextType) else TextType
}
data class Print(val text: Expression, val newline: Boolean, val location: SourceSpan) : Expression {
    override val type = Scalar.UNIT
}
data class MonotonicNanos(val location: SourceSpan) : Expression { override val type = Scalar.LONG }

data class ListView(val original: Expression, override val type: SequenceType, val location: SourceSpan) : Expression

data class Hash(val value: Expression) : Expression { override val type = Scalar.INT }

/** A lexical experimental task is never a first-class escaping value. */
class TaskPlan(
    val handle: String,
    val frameName: String,
    val location: SourceSpan,
    val outer: Set<Slot>,
    val phases: List<List<Statement>>,
    val result: Expression,
    val cleanup: List<Statement>,
) {
    val captures = linkedSetOf<Slot>()
    val spilled = linkedSetOf<Slot>()
}
data class StartTask(val plan: TaskPlan) : Statement
enum class TaskOp { RESUME, CANCEL, RESULT }
data class StepTask(val plan: TaskPlan, val op: TaskOp, val location: SourceSpan) : Expression {
    override val type = if (op == TaskOp.RESULT) Scalar.INT else Scalar.BOOL
}
