package org.kzig.ir

import org.kzig.core.SourceSpan

enum class ConstraintResult { SATISFIED, VIOLATED, UNRESOLVED }

/** Constraints never supply evidence to inference. Both K2 template checks
 * and the call-graph solver use the same exhaustive rule for each domain. */
enum class EffectConstraint(val annotation: String) {
    NO_ALLOC("NoAlloc"), NO_GC_ALLOC("NoGcAlloc"),
    NO_THROW("NoThrow"), NO_BLOCK("NoBlock"), NO_SHARED("NoShared");

    fun checkStorage(domain: AllocationKind): ConstraintResult = when (this) {
        NO_ALLOC -> if (domain == AllocationKind.UNKNOWN) ConstraintResult.UNRESOLVED else ConstraintResult.VIOLATED
        NO_GC_ALLOC, NO_SHARED -> when (domain) {
            AllocationKind.CURRENT, AllocationKind.PARAMETER, AllocationKind.CONTENTS,
            AllocationKind.UNKNOWN -> ConstraintResult.UNRESOLVED
            AllocationKind.GLOBAL -> ConstraintResult.VIOLATED
            AllocationKind.LOCAL -> if (this == NO_GC_ALLOC) ConstraintResult.VIOLATED else ConstraintResult.SATISFIED
            AllocationKind.REGION, AllocationKind.MANUAL, AllocationKind.HOST -> ConstraintResult.SATISFIED
        }
        NO_THROW, NO_BLOCK -> ConstraintResult.SATISFIED
    }
}

data class ConstraintSite(val kind: EffectConstraint, val name: String, val location: SourceSpan)

/** CURRENT is a symbolic allocator. PARAMETER refers to the backing store of
 * a collection. CONTENTS refers to a list reached through a parameter.
 * HOST is non-GC scratch storage owned by a runtime operation, not the user. */
enum class AllocationKind { CURRENT, LOCAL, GLOBAL, REGION, MANUAL, HOST, PARAMETER, CONTENTS, UNKNOWN }

data class AllocationEffect(val kind: AllocationKind, val parameter: Int? = null) {
    init { require((kind == AllocationKind.PARAMETER || kind == AllocationKind.CONTENTS) == (parameter != null)) }
    override fun toString() = if (parameter != null) "${kind.name}($parameter)" else kind.name
}

enum class Escape { NONE, READ_ONLY, READ_WRITE }
/** ATTACHED is foreign storage with a borrowed descriptor. It must survive
 * interprocedural forwarding without acquiring release authority. */
enum class AllocationOrigin { CURRENT, LOCAL, GLOBAL, REGION, MANUAL, ATTACHED }
data class Store(val source: Int, val destination: Int)
data class AllocationStore(val destination: Int, val scope: AllocationOrigin)

/** Intrinsic effects are distinct from reads/writes through parameters.
 * "link(parent, child)" contributes Store(1,0), not a global write. */
data class Effects(
    val escape: Escape = Escape.NONE,
    val reads: Set<Int> = emptySet(),
    val writes: Set<Int> = emptySet(),
    val returns: Set<Int> = emptySet(),
    val publishes: Set<Int> = emptySet(),
    val stores: Set<Store> = emptySet(),
    val freshResult: Boolean = false,
    val mayShare: Boolean = false,
    val maySuspend: Boolean = false,
    val unknown: Boolean = false,
    val promoted: Set<String> = emptySet(),
    val resultScopes: Set<AllocationOrigin> = emptySet(),
    val retainedByResult: Set<Int> = emptySet(),
    val allocationStores: Set<AllocationStore> = emptySet(),
    val releases: Set<Int> = emptySet(),
    val failureParameters: Set<Int> = emptySet(),
    val failureScopes: Set<AllocationOrigin> = emptySet(),
    val replaces: Set<Int> = emptySet(),
    val allocations: Set<AllocationEffect> = emptySet(),
    /** Storage reachable through the return value, distinct from the value's own storage. */
    val retainedScopes: Set<AllocationOrigin> = emptySet(),
    /** Reading a reversed or covariant view also reads its backing sequence. */
    val returnsView: Boolean = false,
    /** Exceptions crossing this boundary, independent of the backend result ABI. */
    val escapingExceptions: Set<String> = emptySet(),
    val mayBlock: Boolean = false,
    val sharedAccesses: Set<AllocationEffect> = emptySet(),
    /** A foreign body cannot discharge compiler-enforced constraints. */
    val unverifiedEffects: Boolean = false,
) {
    fun describe(): String = buildString {
        append("$escape read=$reads write=$writes return=$returns publish=$publishes")
        append(" store=${stores.map { "${it.source}->${it.destination}" }}")
        if (releases.isNotEmpty()) append(" releases=$releases")
        if (replaces.isNotEmpty()) append(" replaces=$replaces")
        if (failureParameters.isNotEmpty() || failureScopes.isNotEmpty()) {
            append(" throws-from=$failureParameters throws-storage=$failureScopes")
        }
        if (retainedByResult.isNotEmpty()) append(" retains=$retainedByResult")
        if (retainedScopes.isNotEmpty()) append(" retains-storage=$retainedScopes")
        if (allocationStores.isNotEmpty()) append(" new-stores=$allocationStores")
        append(" fresh=$freshResult shared=$mayShare suspend=$maySuspend unknown=$unknown")
        append(" caller-storage=$promoted scope=$resultScopes")
        append(" allocations=$allocations")
        append(" throws=$escapingExceptions block=$mayBlock shared-access=$sharedAccesses")
        if (unverifiedEffects) append(" unverified-effects=true")
    }
}

fun KType.tracked(): Boolean = when (this) {
    is ZigNative -> false
    is Scalar -> false
    is OptionalType -> payload.tracked()
    is RecordType -> identity || layout.scan.isNotEmpty()
    else -> true
}
