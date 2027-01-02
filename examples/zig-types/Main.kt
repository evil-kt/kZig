import zig.geometry.*

fun main() {
    val start = Point(10, 20)
    val end = shift(start, Axis.y, 22)
    println(end.y)
    println(bigger(end.x, end.y))
    println(bigger<Long>(7L, 9L))
    println(twice(21))
}
