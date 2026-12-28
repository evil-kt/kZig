package flow

import kzig.CExport

external fun tick(n: Int): Int

private fun pair(a: Int, b: Int) = 10 * a + b
private fun Int.score(x: Int) = this * 10 + x

@CExport
fun ordered(n: Int): Int = pair(tick(n), tick(n + 1)) +
    pair(b = tick(n + 2), a = tick(n + 3)) + tick(n + 4).score(tick(n + 5))

@CExport
fun range_sum(first: Int, last: Int): Int {
    var total = 0
    for (i in first..last) total += i
    return total
}

@CExport
fun control(n: Int): Int {
    var x = n
    var s = 0
    while (x > 0) {
        x--
        if (x == 3) continue
        s += if (x % 2 == 0) x else -x
        if (x == 1) break
    }
    do { s += 1 } while (s < 0)
    return when (s) {
        0 -> 10
        1, 2 -> 11
        else -> s
    }
}

@CExport
fun short_circuit(x: Int): Int = if (x > 0 && tick(x) > 0) 1 else 0

@CExport
fun divide(a: Int, b: Int): Int = a / b

@CExport
fun shift(a: Int, b: Int): Int = a ushr b
