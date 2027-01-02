package org.kzig.ir

/** A checked, nominal call boundary. There is deliberately no body here.
 * Multiple actual tuples can already have the same ABI symbol under @Erased. */
data class LogicalFunction(
    val symbol: String,
    val linkage: Linkage,
    val parameters: List<Slot>,
    val result: KType,
    val location: org.kzig.core.SourceSpan,
    val entry: Boolean = false,
    val sourceName: String = symbol,
    val noEscape: Boolean = false,
    val isolated: Boolean = false,
    val constraints: List<ConstraintSite> = emptyList(),
    val instance: GenericUse? = null,
    val arguments: List<KType> = emptyList(),
    val zigImport: org.kzig.core.ZigImport? = null,
) {
    val declaration get() = requireNotNull(instance).declaration
    var implementation: String = symbol
        private set
    fun bind(physical: String) {
        check(implementation == symbol || implementation == physical)
        implementation = physical
    }
}

/** The K2-independent part of the pre-body proof. targets follow source call order. */
class FunctionCandidate(
    val function: LogicalFunction,
    val dependencies: DependencyTemplate,
    val targets: List<String>,
    val readPath: List<String>? = null,
)

data class FunctionGroups(
    val records: List<RecordType>,
    val readers: Map<String, Int>,
)

/** Counts actual calls to the body lowerer, including unreachable bodies, before tree shaking. */
data class InstantiationStats(
    val signatures: Int = 0, val bodies: Int = 0, val conservative: Int = 0,
) {
    val avoided: Int = signatures - bodies
}
