package hello

import kzig.arena

data class Point(val x: Int, val y: Int)
class Sample(val point: Point)

fun add(x: Int, y: Int): Int = x + y

fun main() {
    val total = arena {
        val sample = Sample(Point(20, 22))
        add(sample.point.x, sample.point.y)
    }
    println("Hello, kZig!")
    println("20 + 22 = $total")
    println("你好，世界 🌏")
}
