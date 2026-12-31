package org.kzig.ir

import org.kzig.core.SourceSpan

/** Source-level regions exist independently of physical functions. IDs of
 * sites and calls are local to the enclosing DependencyTemplate. */
enum class SpecializationRegionKind { LINEAR, LOOP, BRANCH, BARRIER }
enum class RegionLimit { CALL, MEMORY, THROW, CONTROL, UNKNOWN, NON_SCALAR, MULTIPLE_OUTPUTS, NO_RESULT, PINNED }
data class RegionValue(val id: Int, val name: String, val type: String, val scalar: Boolean)

data class SpecializationRegion(
    val id: Int,
    val kind: SpecializationRegionKind,
    val source: SourceSpan,
    val operations: Int,
    val loops: Int,
    val branches: Int,
    val inputs: List<RegionValue>,
    val outputs: List<RegionValue>,
    val parameters: List<Int>,
    val sites: List<Int>,
    val calls: List<Int>,
    val limits: List<RegionLimit>,
)

data class RegionTemplate(val template: Int, val regions: List<SpecializationRegion>)
enum class RegionSkip { UNAVAILABLE, SINGLE_BODY, PINNED, TOO_SMALL, COST }
data class SkippedTemplate(val template: Int, val reason: RegionSkip, val maxOperations: Long)
data class RegionSelection(
    val demand: Boolean, val templates: Int, val analyzed: Int, val skipped: List<SkippedTemplate>,
)
class RegionPlan(
    val templates: List<RegionTemplate>, val profile: DependencyProfile?, val selection: RegionSelection,
)

enum class RegionDecision { UNREACHED, SINGLE_BODY, PINNED, BLOCKED, DISTINCT, TOO_SMALL, COST, CANDIDATE }

/** All costs are static operation counts, independent of the dynamic trip count. */
data class RegionCost(
    val region: SpecializationRegion,
    /** Group numbers follow the enclosing RegionAnalysis.implementations order. */
    val groupIds: List<Int>,
    val groups: List<Int>,
    val copies: Int,
    val duplicateOps: Long,
    val boundaryOps: Long,
    val estimatedSavings: Long,
    val decision: RegionDecision,
)
data class RegionAnalysis(
    val template: Int, val name: String, val signatures: Int, val implementations: List<String>,
    val regions: List<RegionCost>,
)
data class RegionStats(
    val templates: Int, val regions: Int, val physicalOps: Long, val alreadySharedOps: Long,
    val candidates: Int, val duplicateOps: Long, val boundaryOps: Long, val estimatedSavings: Long,
)
data class RegionCostModel(
    val minimumOperations: Int = 6, val call: Int = 1, val scalarTransfer: Int = 1, val helperReturn: Int = 1,
) {
    private fun boundary(copies: Int, ports: Int): Long =
        copies * (call + scalarTransfer.toLong() * ports) + helperReturn

    fun boundary(region: SpecializationRegion, copies: Int) =
        boundary(copies, region.inputs.size + region.outputs.size)

    /** Optimistic bound for the current one-input, one-output extractor. */
    fun couldPay(maxOperations: Long, copies: Int): Boolean =
        copies > 1 && maxOperations * (copies - 1L) > boundary(copies, 2)

    fun profitable(region: SpecializationRegion, copies: Int): Boolean =
        copies > 1 && region.operations >= minimumOperations && region.limits.isEmpty() &&
            region.parameters.isEmpty() && region.sites.isEmpty() && region.calls.isEmpty() &&
            (copies - 1L) * region.operations > boundary(region, copies)
}

/** Identity of one internal helper generated before effect and lifetime analysis. */
data class ExtractedRegion(
    val template: Int, val region: Int, val symbol: String, val kind: SpecializationRegionKind,
    val input: Scalar, val output: Scalar, val source: SourceSpan,
)
data class RegionReport(val functions: List<RegionAnalysis>, val stats: RegionStats, val model: RegionCostModel)
