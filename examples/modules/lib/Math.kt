package math

internal fun scale(x: Int): Int = x * 2

fun sumEven(n: Int): Int {
    var result = 0
    for (i in 1..n) result += scale(i)
    return result
}
