package kotlin.collections

// Validate both ranges before the first store. Subtraction is only reached
// after nonnegative start and count have been established.
internal inline fun copyPositions(
    size: Int, start: Int, capacity: Int, offset: Int, count: Int,
    sameArray: Boolean, copy: (source: Int, destination: Int) -> Unit,
) {
    if (count < 0 || start < 0 || offset < 0 || start > size - count || offset > capacity - count) {
        throw IndexOutOfBoundsException()
    }
    if (sameArray && offset > start && offset - start < count) {
        var i = count
        while (i > 0) {
            i--
            copy(start + i, offset + i)
        }
    } else {
        for (i in 0 until count) copy(start + i, offset + i)
    }
}

internal fun checkFill(size: Int, from: Int, to: Int) {
    if (from > to) throw IllegalArgumentException()
    if (from < 0 || to > size) throw IndexOutOfBoundsException()
}

// Preserve T for value records and managed fields. Kotlin/Native's erased
// Array<Any?> cast assumes a different representation for these slots.
public actual fun <T> Array<out T>.copyInto(
    destination: Array<T>, destinationOffset: Int, startIndex: Int, endIndex: Int,
): Array<T> {
    copyPositions(size, startIndex, destination.size, destinationOffset, endIndex - startIndex,
        this === destination) { from, to -> destination[to] = this[from] }
    return destination
}

internal fun <T> arrayFill(array: Array<T>, from: Int, to: Int, element: T) {
    checkFill(array.size, from, to)
    for (i in from until to) array[i] = element
}

// Array construction resolves to the specialized kZig layout. No runtime
// component-class token is required, including for nullable inline payloads.
@Suppress("TYPE_PARAMETER_AS_REIFIED")
public actual fun <T> Array<T>.copyOf(): Array<T> = Array(size) { this[it] }

@Suppress("TYPE_PARAMETER_AS_REIFIED")
public actual fun <T> Array<T>.copyOf(newSize: Int): Array<T?> =
    Array<T?>(newSize) { if (it < size) this[it] else null }

@Suppress("TYPE_PARAMETER_AS_REIFIED")
public actual fun <T> Array<T>.copyOfRange(fromIndex: Int, toIndex: Int): Array<T> {
    checkCopyOfRangeArguments(fromIndex, toIndex, size)
    if (fromIndex < 0) throw IndexOutOfBoundsException()
    return Array(toIndex - fromIndex) { this[fromIndex + it] }
}

@Suppress("TYPE_PARAMETER_AS_REIFIED")
public actual operator fun <T> Array<T>.plus(element: T): Array<T> =
    Array(size + 1) { if (it < size) this[it] else element }

@Suppress("TYPE_PARAMETER_AS_REIFIED")
public actual operator fun <T> Array<T>.plus(elements: Array<out T>): Array<T> =
    Array(size + elements.size) { if (it < size) this[it] else elements[it - size] }
