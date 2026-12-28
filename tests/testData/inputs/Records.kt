package records

import kzig.CExport
import kzig.CStruct
import kzig.IdentityClass

data class A(val kind: Byte, val id: Int, val flags: Byte)
@CStruct data class B(val a: A, val tail: Int)
data class C(val a: A, val count: Int)
data class Position(var x: Int, var y: Int)
@IdentityClass data class Player(var hp: Int)
data class Event(val player: Player, var position: Position)
data class Message(val number: Int, val event: Event)
class Counter(var n: Int)
value class Vector(var x: Int, var y: Int)
data class Reordered(val a: Byte, val b: Int, val c: Byte)

external fun tick(n: Int): Int
external fun c_record(b: B): B

@CExport
fun round_trip(b: B): B {
    val c = C(b.a, b.tail)
    return c_record(B(c.a.copy(id = c.a.id + 1), c.count))
}

@CExport
fun object_model(): Int {
    val p = Player(100)
    val a = Event(p, Position(1, 2))
    var b = a
    b.position.x = 7
    b.player.hp -= 10
    val other = p.copy()
    val (x, y) = b.position
    if (a.position.x != 1 || x != 7 || y != 2) return -1
    if (a.player !== b.player || p.hp != 90) return -2
    if (other != p || other === p) return -3
    b.position.y++
    b.position.x += 3
    if (b.position != Position(10, 3) || a.position != Position(1, 2)) return -4
    val counter = Counter(10)
    val alias = counter
    alias.n++
    if (counter.n != 11 || counter !== alias || counter == Counter(11)) return -5
    val before = Vector(1, 2)
    var after = before
    after.x++
    if (before.x != 1 || after.x != 2) return -6
    return 42
}

@CExport
fun field_order(): Int {
    val (a, b, c) = Reordered(tick(1).toByte(), tick(2), tick(3).toByte())
    return a.toInt() * 100 + b * 10 + c.toInt()
}
