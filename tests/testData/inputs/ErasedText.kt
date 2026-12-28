enum class Flavor { ICE, MELON }
data class Packet(val id: Int, val title: String?, val value: Any?)
private fun render(value: Any?) = value.toString()

fun main() {
    val values = arrayOf<Any?>(null, "ice", 42, -2L, 3.5, true, '氷', Flavor.MELON,
        Packet(1, "🍉", 3), Packet(2, null, Packet(4, "ok", null)))
    for (item in values) {
        println(item)
        println("value=$item")
        println(render(item))
    }
}
