import kzig.CExport
import kotlin.samples.*

@CExport
fun extra(n: Int): Int {
    val a = n.twicePlus()
    val b = n.twice { it + 1 }
    val c = n.squared
    val d: Int? = if (n < 0) null else n
    val x = n.applyOnce { this + 1 }
    return sumThese(a, b, c, d.orValue(10), x)
}
