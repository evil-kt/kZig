package org.kzig.ir

import org.kzig.core.SourceSpan
import java.lang.management.ManagementFactory

/** A mask is a prefilter, never evidence that two implementations are equivalent. */
object DependencyFlag {
    const val REPRESENTATION = 1
    const val SIZE = 1 shl 1
    const val ALIGNMENT = 1 shl 2
    const val FIELD_OFFSET = 1 shl 3
    const val METHOD = 1 shl 4
    const val IDENTITY = 1 shl 5
    const val GC_SCAN = 1 shl 6
    const val MEMORY = 1 shl 7
    const val STRIDE = 1 shl 8
    const val UNKNOWN = 1 shl 9

    private val labels = listOf("representation", "size", "alignment", "field-offset", "method",
        "identity", "gc-scan", "memory", "stride", "unknown")
    fun describe(mask: Int) = labels.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.joinToString("|").ifEmpty { "none" }
}

/** Ordinals refer to the caller's formal symbols, not to the types of a particular invocation. */
data class DependencySubject(val type: String, val parameters: List<Int>, val direct: Int? = null)
enum class DependencyOp { PARAMETER, RESULT, FIELD, METHOD, BOX, TYPE_TEST, STORAGE, ACCESS, OTHER }
data class DependencySite(
    val op: DependencyOp, val subject: DependencySubject, val mask: Int, val at: SourceSpan,
    val member: String? = null, val slot: Int? = null,
)
data class DependencyCall(
    val callee: Int, val arguments: List<DependencySubject>, val at: SourceSpan,
)
data class DependencyTemplate(
    val id: Int, val declaration: GenericDeclaration, val sites: List<DependencySite>,
    val calls: List<DependencyCall>, val expanded: Boolean,
)

/** Transient pointers to *existing* lowered operations. Dropped after layout resolution.
 * No K2 node or symbol crosses the lowering boundary. */
class DependencyInputs {
    val operations = mutableMapOf<Int, Expression>()
    val targets = mutableMapOf<Int, String>()
}

class DependencyPlan(
    val templates: List<DependencyTemplate>,
    val bindings: Map<String, DependencyInputs>,
    val profile: DependencyProfile?,
    val regions: RegionPlan? = null,
)

data class ParameterDependency(
    val name: String, val direct: Int, val composite: Int, val forwarded: Int,
) {
    val mask = direct or composite or forwarded
}
data class TemplateDependencies(val template: DependencyTemplate, val parameters: List<ParameterDependency>)
data class ResolvedDependencies(
    val template: Int, val symbol: String, val implementation: String,
    val facts: List<Int>, val targets: List<String>,
)
data class DependencyStats(
    val templates: Int, val parameters: Int, val sites: Int, val edges: Int,
    val instances: Int, val facts: Int, val cacheHits: Int, val cacheMisses: Int,
)
data class GenericDependencies(
    val declarations: List<TemplateDependencies>, val resolutions: List<ResolvedDependencies>,
    val facts: List<String>, val stats: DependencyStats,
)

/** Only opt-in diagnostics carry nondeterministic measurements. The byte counter
 * measures cumulative allocation on this JVM thread, not retained heap or RSS. */
class DependencyProfile {
    private val counter = runCatching {
        (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
    }.getOrNull()
    private var allocated = 0L
    private var elapsed = 0L
    fun <T> measure(block: () -> T): T {
        val before = counter?.currentThreadAllocatedBytes ?: 0
        val start = System.nanoTime()
        val result = block()
        elapsed += System.nanoTime() - start
        allocated += (counter?.currentThreadAllocatedBytes ?: 0) - before
        return result
    }
    fun describe(prefix: String = "dependency") =
        "${prefix}TimeNs=$elapsed ${prefix}AllocatedBytes=${if (counter == null) "unavailable" else allocated}"
}
