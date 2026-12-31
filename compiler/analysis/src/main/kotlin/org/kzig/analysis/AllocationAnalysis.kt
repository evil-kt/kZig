package org.kzig.analysis

import org.kzig.core.*
import org.kzig.ir.*

/** Both the source-level check and runtime selection must agree on hidden
 * allocations. The former runs before optional stack placement, the latter
 * on the optimized program. List growth has its own backing allocator. */
internal inline fun Expression.currentAllocation(at: SourceSpan, emit: (String, SourceSpan) -> Unit) {
    when (this) {
        is Construct -> if (type.identity && !stack && !manual) emit("new $type", location)
        is Copy -> if (type.identity) emit("copy $type", at)
        is Pack -> if (!value.type.byReference) emit("box ${value.type.name}", at)
        is ListView -> emit("covariant list view", location)
        is NewSequence -> emit("array storage", location)
        is SequenceCall -> when (op) {
            SequenceOp.COPY, SequenceOp.REVERSE -> emit(op.name, location)
            SequenceOp.GET -> if ((args.first().type as SequenceType).projectsElements) emit(op.name, location)
            else -> Unit
        }
        is TextCall -> if (op.allocates) emit(op.name, location)
        is ExceptionMessage -> materializeAt?.let { emit("formatted exception message", it) }
        else -> Unit
    }
}

/** The list itself and lists stored in its elements can grow independently. */
internal class BackingStores(val direct: Set<AllocationEffect>, val contents: Set<AllocationEffect>)
