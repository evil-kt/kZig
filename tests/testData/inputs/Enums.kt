enum class Color { RED, GREEN, BLUE }
enum class Solo { ONLY }
data class Pixel(val color: Color, val value: Int)
private fun test(c: Color) = when (c) {
    Color.RED -> 1
    Color.GREEN -> 2
    Color.BLUE -> 3
}

private fun choose(n: Int): Color? = if (n == 2) null else Color.values()[n]
private fun lookup(key: String) = try { Color.valueOf(key).ordinal } catch (_: IllegalArgumentException) { -1 }

fun main() {
    val c = Color.valueOf("GREEN")
    println(c.name)
    println(c.ordinal)
    println(c)
    println(test(c))
    println(c === Color.GREEN)
    println(c < Color.BLUE)
    val a: Any = c
    val b: Any = Color.GREEN
    println(a === b)
    println((a as Color).ordinal)
    println(Color.values().size)
    val mutable = Color.values()
    mutable[0] = Color.BLUE
    println(Color.entries[0])
    for (v in Color.entries) println(v.name)
    println(enumValues<Color>()[2])
    println(enumValueOf<Color>("RED"))
    println(Pixel(c, 42))
    println(lookup("blue"))
    println(Solo.ONLY.name)
    for (i in 0..2) println(choose(i)?.name ?: "none")
}
