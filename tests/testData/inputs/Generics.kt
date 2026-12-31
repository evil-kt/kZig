package poly

import kzig.CExport

class Player(val hp: Int)
class Team(val points: Int)
class Holder<@kzig.AllowAnyBound T>(val value: T)

interface Score { fun score(): Int }
data class Number(var n: Int) : Score {
    override fun score() = n
}
data class XY(val x: Int, val y: Int) : Score {
    override fun score() = x + y
}
class PlayerScore(val p: Player) : Score {
    override fun score() = p.hp
}

fun <@kzig.AllowAnyBound T> id(x: T): T = x
fun sum(score: Score) = score.score()
fun choose(n: Int): Score = if (n > 0) Number(n) else XY(1, 2)
fun read(x: Any): Int = if (x is Number) x.n else 0
inline fun <@kzig.AllowAnyBound reified T> matches(x: Any): Boolean = x is T

@CExport
fun polymorphic(n: Int): Int {
    val pair = Pair(n, Player(n + 1))
    val team = Team(n + 2)
    val a = Holder(pair.second)
    val b = Holder(team)
    if (id(a.value) !== pair.second || id(b.value) !== team) return -1
    val vec = id(XY(2, 3))
    if (vec.score() != 5 || sum(vec) != 5) return -2
    var original = Number(n)
    val boxed: Any = original
    val asScore: Score = original
    original.n++
    if (sum(asScore) != n || read(boxed) != n || original.n != n + 1) return -3
    if (!matches<Number>(boxed) || matches<XY>(boxed)) return -4
    val selected = choose(n)
    if (sum(selected) != if (n > 0) n else 3) return -5
    val player = PlayerScore(pair.second)
    if (sum(player) != n + 1 || sum(player) != player.score()) return -6
    return pair.first + pair.second.hp + b.value.points
}
