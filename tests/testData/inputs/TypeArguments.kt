data class Sample<@kzig.AllowAnyBound T>(val item: T?, val fallback: T)
data class Nested<@kzig.AllowAnyBound T>(val slot: Sample<T>, val id: Int)
data class Vector(val x: Int, val y: Int)
private fun <@kzig.AllowAnyBound T> take(cell: Sample<T>) = cell.item ?: cell.fallback
private fun <@kzig.AllowAnyBound T> keep(x: T?, fallback: T): T = x ?: fallback

fun main() {
    val good = Nested(Sample(42, 0), 1)
    val empty = Nested(Sample(null, 2), 3)
    val label = Nested(Sample(null, "ok"), 4)
    val vec = Nested(Sample(null, Vector(40, 2)), 5)
    println(take(good.slot))
    println(take(empty.slot))
    println(take(label.slot))
    println(take(vec.slot))
    println(keep<Int>(null, 42))
    println(keep<String>("kept", "ignored"))
    println(empty.hashCode())
    println(vec.slot.item?.x ?: -1)
}
