import kzig.*
fun main(args: Array<String>) {
    val n = args[0].toInt()
    try {
        println(arena(strict = true) { n.coerceIn(12, -9) })
    } catch (e: IllegalArgumentException) {
        val cause = IllegalStateException("middle", e)
        try { throw AssertionError("outer", cause) }
        finally { LocalGC.collect() }
    }
}
