import kzig.arena

fun mix(value: Int, distance: Int): Int = arena(strict = true, capacity = 4096) {
    val a = intArrayOf(value, value.rotateLeft(distance).countOneBits(), -3)
    val b = a.copyOf().filter { it > 0 }
    val c = "αβΩ".substring(1).toCharArray()
    val final = c.concatToString(1, 2)
    c[1] = 'x'
    if (final[0].lowercaseChar() != 'ω') -1 else b.sum()
}
