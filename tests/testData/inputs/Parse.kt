fun intOrFailure(s: String, radix: Int): Int {
    return try {
        s.toInt(radix)
    } catch (e: NumberFormatException) {
        -42
    } catch (e: IllegalArgumentException) {
        -43
    }
}

fun parse(s: String?): Long = s?.trim()?.toLongOrNull() ?: -1L

fun main(args: Array<String>) {
    println(parse(null))
    for (s in args) {
        val t = s.trim()
        println("${s.isEmpty()} ${s.isNotEmpty()} ${s.isBlank()} ${s.isNotBlank()} ${parse(s)}")
        println("${t.toByteOrNull()} ${t.toShortOrNull()} ${t.toIntOrNull()} ${t.toLongOrNull()}")
        for (radix in intArrayOf(1, 2, 8, 10, 16, 36, 37)) {
            println(intOrFailure(t, radix))
        }
    }
    val maybes = arrayOfNulls<Int>(3)
    maybes[1] = 2
    for (i in maybes) println(i)
}
