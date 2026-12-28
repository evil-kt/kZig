package variance

import kzig.*

interface Score { fun score(): Int }
data class XY(val x: Int, val y: Int) : Score {
    override fun score() = x + y
}
class Player(val points: Int) : Score {
    override fun score() = points
}

fun asList(x: List<XY>): List<Any> = x
fun scoreAt(x: List<Score>, i: Int) = x[i].score()

@CExport
fun widen(n: Int): Int {
    val items = ArrayList<XY>(1)
    items.add(XY(40, 2))
    val view: List<Any> = asList(items)
    val saved = view[0] as XY
    for (i in 1..n) items.add(XY(i, 1))
    items[0] = XY(21, 0)
    LocalGC.collect()
    if (saved.x != 40 || view.size != n + 1) return -1
    val first = view[0] as XY
    if (first.x != 21 || scoreAt(items, 0) != 21) return -2
    val alias: List<Score> = items
    val reverse = alias.asReversed()
    if (reverse[0].score() != n + 1) return -3
    val player = Player(42)
    val players = listOf(player)
    val objects: List<Any> = players
    if ((objects[0] as Player) !== player) return -4
    return first.x + alias[0].score()
}
