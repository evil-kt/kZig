package kotlin.text

internal actual fun String.nativeIndexOf(ch: Char, fromIndex: Int): Int {
    for (i in fromIndex.coerceAtLeast(0) until length) if (this[i] == ch) return i
    return -1
}

internal actual fun String.nativeLastIndexOf(ch: Char, fromIndex: Int): Int {
    for (i in fromIndex.coerceAtMost(lastIndex) downTo 0) if (this[i] == ch) return i
    return -1
}

internal actual fun String.nativeIndexOf(str: String, fromIndex: Int): Int {
    val first = fromIndex.coerceAtLeast(0)
    if (str.length == 0) return first.coerceAtMost(length)
    for (i in first..(length - str.length)) {
        if (this[i] == str[0] && regionMatches(i, str, 0, str.length, false)) return i
    }
    return -1
}

internal actual fun String.nativeLastIndexOf(str: String, fromIndex: Int): Int {
    val first = fromIndex.coerceAtMost(length - str.length)
    if (str.length == 0) return first.coerceAtLeast(-1)
    for (i in first downTo 0) {
        if (this[i] == str[0] && regionMatches(i, str, 0, str.length, false)) return i
    }
    return -1
}

public actual fun CharSequence.repeat(n: Int): String {
    if (n < 0) throw IllegalArgumentException("Count 'n' must be non-negative, but was $n.")
    if (length == 0 || n == 0) return ""
    if (n == 1) return toString()
    if (n > Int.MAX_VALUE / length) throw OutOfMemoryError()
    val source = toString()
    val result = CharArray(n * length)
    for (i in 0 until n) source.toCharArray(result, i * length, 0, length)
    return result.concatToString()
}

private fun String.replaceCharacters(old: Char, new: Char, ignoreCase: Boolean, first: Boolean): String {
    val start = indexOf(old, 0, ignoreCase)
    if (start < 0) return this
    val result = toCharArray()
    result[start] = new
    if (!first) for (i in start + 1 until length) {
        if (this[i].equals(old, ignoreCase)) result[i] = new
    }
    return result.concatToString()
}

public actual fun String.replace(oldChar: Char, newChar: Char, ignoreCase: Boolean): String =
    replaceCharacters(oldChar, newChar, ignoreCase, false)

public actual fun String.replaceFirst(oldChar: Char, newChar: Char, ignoreCase: Boolean): String =
    replaceCharacters(oldChar, newChar, ignoreCase, true)

// Two passes give the exact buffer length. Empty patterns match the gaps
// between UTF-16 code units, including both ends, and must always advance.
private fun String.replaceText(old: String, new: String, ignoreCase: Boolean, first: Boolean): String {
    val step = old.length.coerceAtLeast(1)
    var index = indexOf(old, 0, ignoreCase)
    if (index < 0) return this
    val start = index
    var count = 0L
    while (index >= 0) {
        count++
        if (first || index == length) break
        index = indexOf(old, index + step, ignoreCase)
    }
    val total = length.toLong() + count * (new.length.toLong() - old.length.toLong())
    if (total > Int.MAX_VALUE.toLong()) throw OutOfMemoryError()
    val result = CharArray(total.toInt())
    var src = 0
    var dst = 0
    index = start
    while (index >= 0) {
        toCharArray(result, dst, src, index)
        dst += index - src
        new.toCharArray(result, dst, 0, new.length)
        dst += new.length
        src = index + old.length
        if (first || index == length) break
        index = indexOf(old, index + step, ignoreCase)
    }
    toCharArray(result, dst, src, length)
    return result.concatToString()
}

public actual fun String.replace(oldValue: String, newValue: String, ignoreCase: Boolean): String =
    replaceText(oldValue, newValue, ignoreCase, false)

public actual fun String.replaceFirst(oldValue: String, newValue: String, ignoreCase: Boolean): String =
    replaceText(oldValue, newValue, ignoreCase, true)
