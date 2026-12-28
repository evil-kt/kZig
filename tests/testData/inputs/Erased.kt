interface Sized { fun size(): Int }
data class Small(val n: Int) : Sized { override fun size() = n }
class Large(val n: Int) : Sized { override fun size() = n * 2 }

private fun asInt(x: Any?): Int = try { x as Int } catch (_: NullPointerException) { -9 }
    catch (_: ClassCastException) { -8 }
private fun optionalInt(x: Any?): Int = try { (x as Int?) ?: -2 } catch (_: ClassCastException) { -8 }
private fun checked(x: Any?): String = try {
    val present = x!!
    if (present is String) present else "other"
} catch (_: NullPointerException) { "empty" }

private fun project(n: Int?): Any? = n
private fun ref(n: Int): Large? = if (n == 0) null else Large(n)
private fun boxed(n: Int): Any? = ref(n)

fun main() {
    val items = arrayOf<Any?>(null, 42, "cat", Small(7), Large(3), project(88), project(null), boxed(0), boxed(2))
    for (item in items) {
        println("${item == null} ${item is String?} ${item is Sized} ${item is Sized?}")
        println("${asInt(item)} ${optionalInt(item)} ${checked(item)} ${item as? Int}")
        val value = item as? Sized
        println("${value?.size() ?: -1} ${(item as? Small)?.n} ${(item as? Large)?.n}")
        println("${item == 42} ${item == "cat"}")
    }
    val a: Any? = null
    val b: Any? = 42
    println(a.hashCode())
    println(b.hashCode())
    val ints: List<Int?> = listOf(1, null, 42)
    val wide: List<Any?> = ints
    println(wide[0] is Int)
    println(wide[1] == null)
    println(wide[2] as? Int)
    println(wide.asReversed()[0] as? Int)
    val refs: List<Large?> = listOf(Large(7), null)
    val items2: List<Any?> = refs
    println((items2[0] as? Large)?.n)
    println(items2[1] == null)
}
