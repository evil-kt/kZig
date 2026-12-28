package org.kzig.ir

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
        if (allocationStores.isNotEmpty()) append(" new-stores=$allocationStores")
        append(" fresh=$freshResult shared=$mayShare suspend=$maySuspend unknown=$unknown")
        append(" caller-storage=$promoted scope=$resultScopes")
    }
}

fun KType.tracked(): Boolean = when (this) {
    is Scalar -> false
    is OptionalType -> payload.tracked()
    is RecordType -> identity || layout.scan.isNotEmpty()
    else -> true
}
