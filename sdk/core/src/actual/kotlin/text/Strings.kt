package kotlin.text

internal external fun kzFromChars(array: CharArray, start: Int, size: Int): String

internal actual fun unsafeStringFromCharArray(array: CharArray, start: Int, size: Int): String =
    kzFromChars(array, start, size)

internal fun toCharArray(
    source: String, destination: CharArray, destinationOffset: Int, startIndex: Int, size: Int,
): CharArray {
    // Validate both ranges before mutating the caller's destination.
    if (size < 0 || startIndex < 0 || startIndex > source.length - size ||
        destinationOffset < 0 || destinationOffset > destination.size - size) throw IndexOutOfBoundsException()
    for (i in 0 until size) destination[destinationOffset + i] = source[startIndex + i]
    return destination
}

public actual fun String.regionMatches(
    thisOffset: Int, other: String, otherOffset: Int, length: Int, ignoreCase: Boolean,
): Boolean = regionMatchesImpl(thisOffset, other, otherOffset, length, ignoreCase)

public actual fun CharSequence.regionMatches(
    thisOffset: Int, other: CharSequence, otherOffset: Int, length: Int, ignoreCase: Boolean,
): Boolean = regionMatchesImpl(thisOffset, other, otherOffset, length, ignoreCase)
