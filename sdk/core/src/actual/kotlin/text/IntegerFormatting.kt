package kotlin.text

@PublishedApi
internal fun intToString(value: Int, radix: Int): String = longToString(value.toLong(), radix)

// Keep the accumulator nonpositive. abs(Long.MIN_VALUE) would overflow.
// 64 binary digits plus a possible sign bound the temporary buffer.
@PublishedApi
internal fun longToString(value: Long, radix: Int): String {
    val base = checkRadix(radix).toLong()
    val buffer = CharArray(65)
    var next = buffer.size
    var number = if (value > 0L) -value else value
    do {
        val digit = -(number % base).toInt()
        buffer[--next] = if (digit < 10) ('0'.code + digit).toChar() else ('a'.code + digit - 10).toChar()
        number /= base
    } while (number != 0L)
    if (value < 0L) buffer[--next] = '-'
    return buffer.concatToString(next, buffer.size)
}
