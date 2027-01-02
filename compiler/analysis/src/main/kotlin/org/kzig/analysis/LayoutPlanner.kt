package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*

/** Decide the unique layout only after collecting all source and library constraints. */
class LayoutPlanner(private val pointerBytes: Int = 8) {
    private val done = linkedSetOf<RecordType>()
    private val active = mutableSetOf<RecordType>()

    fun plan(records: Collection<RecordType>, defaultC: Boolean, deferBounds: Boolean = false): List<RecordType> {
        // The containment graph includes nullable and depth-limited fields.
        // A cutoff on physical expansion cannot close a recursive value cycle.
        records.forEach { checkFinite(it, emptyList()) }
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
            if (record.mustAuto) fail(record.source, "layout constraint conflict: ${record.cReason} requires C layout, but $record has @MustAuto")
            if (record.fields.isEmpty()) fail(record.source, "empty C structure: ${record.cReason}")
            for (field in record.fields) {
                val path = "${record.cReason}.${field.name} -> ${field.type}"
                if (field.inlineDepth != null) fail(field.source, "@Inline field in C layout: $path")
                when (val nested = field.type) {
                    is ZigNative -> if (!nativeCField(nested))
                        fail(field.source, "unsupported projected type in C layout: $path")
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
        for (record in done) try {
            layout(record)
        } catch (_: ArithmeticException) {
            fail(record.source, "layout of $record exceeds the supported size in bytes")
        }
        if (!deferBounds) validateBounds()
        return done.toList()
    }

    /** A newly discovered C owner can change the size of an existing child. */
    internal fun validateBounds() {
        for (record in done) with(record.layout) {
            record.bounds.violation(size, alignment)?.let {
                fail(record.source, "$it for $record: size=$size align=$alignment" +
                    (record.cReason?.let { reason -> " via $reason" } ?: ""))
            }
        }
    }

    private fun checkFinite(record: RecordType, path: List<String>) {
        if (record in done) return
        if (!active.add(record)) {
            fail(record.source, "infinite inline layout: ${(path + record.qualifiedName).joinToString(" -> ")}")
        }
        for (field in record.fields) {
            val type = (field.type as? OptionalType)?.payload ?: field.type
            if (type is RecordType && !type.identity) checkFinite(type, path + "$record.${field.name}")
        }
        active.remove(record)
        done.add(record)
    }

    /** Expand source paths, never the child's sorted storage. In particular,
     * a C child contributes no padding or ordering constraint to its host. */
    private fun fields(record: RecordType): List<Field> = buildList {
        fun expand(path: List<Field>, remaining: Int) {
            val leaf = path.last()
            val t = leaf.type
            if (remaining > 0 && t is RecordType && !t.identity && !t.enumeration && t.fields.isNotEmpty()) {
                for (child in t.fields) expand(path + child, remaining - 1)
            } else {
                if (size >= 65536) fail(leaf.source, "layout of $record exceeds the physical field budget (65536)")
                add(Field(path.joinToString(".") { it.name }, t, leaf.mutable, leaf.source, expandedPath = path))
            }
        }
        for (field in record.fields) {
            val depth = field.inlineDepth
            if (depth == null) add(field) else {
                val type = field.type
                if (depth < 1 || type !is RecordType || type.identity || type.enumeration || type.fields.isEmpty()) {
                    fail(field.source, "@Inline requires a concrete, non-null value class at $record.${field.name}, found $type")
                }
                expand(listOf(field), depth)
            }
        }
    }

    private fun layout(record: RecordType) {
        val physical = if (record.cLayout) record.fields.toList() else fields(record).sortedByDescending { alignment(it.type) }
        var end = 0
        val offsets = linkedMapOf<Field, Int>()
        val scan = mutableListOf<Int>()
        for (field in physical) {
            val type = field.type
            if (type is ZigNative && !fixedStorage(type)) {
                fail(field.source, "native field requires a fixed ZigArray, closure or native pointer: ${type.name}")
            }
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
    }

    private fun nativeCField(type: KType): Boolean = when (type) {
        is Scalar -> type.bytes > 0
        is ZigNative -> type.isCPointer || type.kind == NativeKind.ARRAY && type.number > 0 && nativeCField(type.element)
        else -> false
    }

    private fun fixedStorage(type: KType): Boolean = when (type) {
        is Scalar -> type.bytes > 0
        is ZigNative -> type.kind == NativeKind.POINTER || type.kind == NativeKind.FUNCTION || type.kind == NativeKind.CLOSURE ||
            type.kind == NativeKind.ARRAY && type.number > 0 && fixedStorage(type.element)
        else -> false
    }

    fun size(type: KType): Int = when (type) {
        is ZigNative -> when (type.kind) {
            NativeKind.TYPE, NativeKind.LENGTH -> 0
            NativeKind.ARRAY -> Math.multiplyExact(type.number, size(type.element))
            NativeKind.SLICE, NativeKind.CLOSURE -> 2 * pointerBytes
            NativeKind.INT, NativeKind.UINT, NativeKind.FLOAT -> maxOf(1, Integer.highestOneBit((type.number - 1) / 8) * 2)
            else -> pointerBytes
        }
        is ExceptionType -> error("exception field must be rejected before layout")
        TextType -> 2 * pointerBytes
        is Scalar -> type.bytes
        is OptionalType -> align(Math.addExact(size(type.payload), 1), alignment(type.payload))
        is SequenceType, is RefType, is DynamicType -> pointerBytes
        is RecordType -> if (type.identity) pointerBytes else type.layout.size
    }

    fun alignment(type: KType): Int = when (type) {
        is ZigNative -> when (type.kind) {
            NativeKind.TYPE, NativeKind.LENGTH -> 1
            NativeKind.ARRAY -> alignment(type.element)
            NativeKind.INT, NativeKind.UINT, NativeKind.FLOAT -> minOf(16, size(type))
            else -> pointerBytes
        }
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
