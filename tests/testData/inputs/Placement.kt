package life
import kzig.CExport

class Value(var n: Int)

@CExport
fun stack_value(n: Int): Int {
    val x = Value(n)
    x.n += 1
    return x.n
}

@CExport
fun batch(n: Int): Int {
    val values = Array(n) { i -> Value(i) }
    var sum = 0
    for (i in 0 until n) sum += values[i].n
    return sum
}

@CExport
fun cleanup(n: Int): Int {
    val x = Value(n)
    try { return x.n } finally { x.n = 0 }
}
