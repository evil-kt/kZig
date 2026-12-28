data class Point(val n: Int)
data class Row(val key: Int?, val message: String?, val point: Point?)

private fun maybe(x: Int): Int? = if (x == 4) null else x
private fun point(x: Int): Point? = if (x == 3) null else Point(x)

private fun inspect(x: Int): Int {
    val p = point(x)
    val a = p?.n ?: 42
    val m = maybe(x)
    return if (m == null) a else m + 1
}

private fun checked(n: Int?) = try { n!! } catch (_: NullPointerException) { -1 }

fun main() {
    for (x in 1..6) {
        val row = Row(maybe(x), if (x == 1) null else "n=$x", point(x))
        val clone = row.copy()
        println(row)
        println(row == clone)
        println(row.hashCode())
        println("${row.key} ${row.message?.length} ${row.point?.n} ${inspect(x)} ${checked(row.key)}")
    }
    val a = arrayOf<Int?>(1, null, -2)
    a[0] = null
    a[1] = 42
    for (i in a) println(i)
    println(a[0] == a[2])
    println(a[1] == 42)
    println(a[2] != null)
}
