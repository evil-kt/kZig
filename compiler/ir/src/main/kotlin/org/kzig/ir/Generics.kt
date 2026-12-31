package org.kzig.ir

import org.kzig.core.SourceSpan

data class StorageBounds(val minSize: Int? = null, val maxSize: Int? = null, val maxAlign: Int? = null) {
    fun violation(size: Int, alignment: Int): String? = when {
        minSize != null && size < minSize -> "@MinSize($minSize) requires a larger representation"
        maxSize != null && size > maxSize -> "@MaxSize($maxSize) exceeded"
        maxAlign != null && alignment > maxAlign -> "@MaxAlign($maxAlign) exceeded"
        else -> null
    }
}

enum class RepresentationPolicy { AUTO, SPECIALIZED, ERASED }
data class TypeParameter(
    val name: String,
    val upper: List<String>,
    val lower: String?,
    val bounds: StorageBounds,
    val policy: RepresentationPolicy,
    val requireC: Boolean,
    val source: SourceSpan,
)

data class SpecializationLimit(val count: Int = 32, val strict: Boolean = false)

/** Identity distinguishes overloads with the same source name. */
class GenericDeclaration(
    val name: String, val source: SourceSpan, val parameters: List<TypeParameter>,
    val limit: SpecializationLimit, val function: Boolean,
)

class GenericUse(
    val declaration: GenericDeclaration, val arguments: List<KType>, val at: SourceSpan,
) {
    var record: RecordType? = null
    var symbol: String? = null
}

data class StorageRange(val minSize: Int, val maxSize: Int, val minAlign: Int, val maxAlign: Int)
data class GenericSummary(
    val declaration: GenericDeclaration, val instances: Int, val ranges: Map<String, StorageRange>,
    val storage: StorageRange? = null,
    val implementations: Int? = null,
    val layouts: Int? = null,
)

fun KType.describeType(): String = when (this) {
    is RecordType -> qualifiedName
    is OptionalType -> payload.describeType() + "?"
    is SequenceType -> "$kind<${element.describeType()}>"
    is RefType -> "$kind<${value.describeType()}>"
    else -> name
}
