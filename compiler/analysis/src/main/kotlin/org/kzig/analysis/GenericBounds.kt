package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*

/** Each observation precedes representation sharing. Validate against the
 * final standalone layout, after transitive C constraints have propagated. */
internal fun LayoutPlanner.validateArguments(uses: List<GenericUse>): List<GenericSummary> =
    uses.groupBy { it.declaration }.map { (declaration, instances) ->
        val ranges = linkedMapOf<String, StorageRange>()
        declaration.parameters.forEachIndexed { i, parameter ->
            var unknown = false
            val observations = instances.mapNotNull { instance ->
                val type = instance.arguments[i]
                fun fail(message: String): Nothing = throw CompilationError(Diagnostic(Stage.IR,
                    "${declaration.name}.${parameter.name} = ${type.describeType()}: $message", instance.at,
                    related = listOf(parameter.source)))
                if (parameter.requireC && (type !is RecordType || !type.cLayout)) fail("@CStructOnly requires C layout")
                if (type is ZigNative && type.kind in setOf(NativeKind.NAMED, NativeKind.RESULT, NativeKind.ERROR)) {
                    if (parameter.bounds != StorageBounds()) fail("layout bound requires Zig semantic analysis")
                    unknown = true
                    return@mapNotNull null
                }
                if (type is ExceptionType || type is OptionalType && type.payload is ExceptionType) {
                    if (parameter.bounds != StorageBounds()) fail("no fixed portable size for an exception")
                    unknown = true
                    return@mapNotNull null
                }
                val bytes = size(type)
                val align = alignment(type)
                parameter.bounds.violation(bytes, align)?.let {
                    fail("$it (size=$bytes align=$align)" + ((type as? RecordType)?.cReason?.let { s -> " via $s" } ?: ""))
                }
                bytes to align
            }
            if (!unknown) ranges[parameter.name] = StorageRange(
                observations.minOf { it.first }, observations.maxOf { it.first },
                observations.minOf { it.second }, observations.maxOf { it.second })
        }
        val layouts = instances.mapNotNull { it.record?.layout }
        val storage = if (layouts.isEmpty()) null else StorageRange(
            layouts.minOf { it.size }, layouts.maxOf { it.size },
            layouts.minOf { it.alignment }, layouts.maxOf { it.alignment })
        GenericSummary(declaration, instances.size, ranges, storage)
    }
