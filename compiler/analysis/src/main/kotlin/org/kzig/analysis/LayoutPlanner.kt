package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*

/** Decide the unique layout only after collecting all source and library constraints. */
class LayoutPlanner(private val pointerBytes: Int = 8) {
    private val done = linkedSetOf<RecordType>()
    private val active = mutableSetOf<RecordType>()

    fun plan(records: Collection<RecordType>, defaultC: Boolean): List<RecordType> {
        val pending = ArrayDeque<RecordType>()
        for (record in records) {
            if (record.explicitC && record.identity) fail(record.source, "@CStruct requires a value type: $record")
            if (record.explicitC || defaultC && !record.identity && !record.enumeration) {
                record.cReason = if (record.explicitC) "@CStruct $record" else "DefaultCStruct $record"
                pending.addLast(record)
            }
        }
        while (pending.isNotEmpty()) {
            val record = pending.removeFirst()
            if (record.fields.isEmpty()) fail(record.source, "empty C structure: ${record.cReason}")
            for (field in record.fields) {
                val path = "${record.cReason}.${field.name} -> ${field.type}"
                when (val nested = field.type) {
                    is RecordType -> {
                        if (nested.enumeration) fail(field.source, "enum in C layout, export an explicit integer: $path")
                        if (nested.identity) fail(field.source, "managed reference in C layout: $path")
                        if (!nested.cLayout) {
                            nested.cReason = path
                            pending.addLast(nested)
                        }
                    }
                    TextType -> fail(field.source, "string in C layout: $path")
                    is OptionalType -> fail(field.source, "nullable inline value in C layout: $path")
                    is ExceptionType -> fail(field.source, "unsupported exception field: $path")
                    is RefType -> fail(field.source, "reference in C layout: $path")
                    is DynamicType -> fail(field.source, "erased value in C layout: $path")
                    is SequenceType -> fail(field.source, "managed container in C layout: $path")
                    is Scalar -> if (nested.bytes == 0) fail(field.source, "invalid C field: $path")
                }
            }
        }
        records.forEach { layout(it, emptyList()) }
        return done.toList()
    }

    private fun layout(record: RecordType, path: List<String>) {
        if (record in done) return
        if (!active.add(record)) {
            fail(record.source, "infinite inline layout: ${(path + record.qualifiedName).joinToString(" -> ")}")
        }
        for (field in record.fields) {
            val type = (field.type as? OptionalType)?.payload ?: field.type
            if (type is RecordType && !type.identity) layout(type, path + "$record.${field.name}")
        }
        val physical = if (record.cLayout) record.fields.toList() else {
            record.fields.sortedByDescending { alignment(it.type) }
        }
        var end = 0
        val offsets = linkedMapOf<Field, Int>()
        val scan = mutableListOf<Int>()
        for (field in physical) {
            val type = field.type
            val offset = align(end, alignment(type))
            offsets[field] = offset
            // The runtime tests presence before tracing these potential offsets.
            val payload = (type as? OptionalType)?.payload ?: type
            if (payload is SequenceType || payload is DynamicType || payload is RefType || payload == TextType) scan.add(offset)
            if (payload is RecordType) {
                if (payload.identity) scan.add(offset)
                else payload.layout.scan.forEach { scan.add(it + offset) }
            }
            end = Math.addExact(offset, size(type))
        }
        val alignment = physical.maxOfOrNull { alignment(it.type) } ?: 1
        record.layout = Layout(align(end.coerceAtLeast(1), alignment), alignment, physical, offsets, scan)
        active.remove(record)
        done.add(record)
    }

    private fun size(type: KType): Int = when (type) {
        is ExceptionType -> error("exception field must be rejected before layout")
        is DynamicType, TextType -> 2 * pointerBytes
        is Scalar -> type.bytes
        is OptionalType -> align(Math.addExact(size(type.payload), 1), alignment(type.payload))
        is SequenceType, is RefType -> pointerBytes
        is RecordType -> if (type.identity) pointerBytes else type.layout.size
    }

    private fun alignment(type: KType): Int = when (type) {
        is ExceptionType -> error("exception field must be rejected before layout")
        is DynamicType, TextType -> pointerBytes
        is Scalar -> type.bytes
        is OptionalType -> alignment(type.payload)
        is SequenceType, is RefType -> pointerBytes
        is RecordType -> if (type.identity) pointerBytes else type.layout.alignment
    }

    private fun align(value: Int, by: Int) = Math.addExact(value, by - 1) and -by
    private fun fail(where: SourceSpan, message: String): Nothing = throw CompilationError(Diagnostic(Stage.IR, message, where))
}
