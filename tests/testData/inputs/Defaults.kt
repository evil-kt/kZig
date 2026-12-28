package defaults

import kzig.CExport

const val Base = 10
external fun step(n: Int): Int
data class Point(val x: Int, val y: Int = x * 2)

private fun combine(a: Int = step(1), b: Int = step(2), c: Int = a + b) = Base * a + b + c

@CExport
fun defaults(): Int {
    val p = Point(step(3))
    return combine(b = step(4)) + p.x + p.y
}

@CExport
fun named(): Int = combine(c = step(9), b = step(3), a = step(3))
