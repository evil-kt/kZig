package demo.math
import zig.types.*
import zig.native.bridge.*
data class Point(val x: Int, val y: Int)
fun calc(p: Point): Int = sum(p.x, p.y)
fun triple(x: Int): Int = x * 3
private fun privateName(x: Int) = x * 5
fun main() { println(roundtrip(12)) }
